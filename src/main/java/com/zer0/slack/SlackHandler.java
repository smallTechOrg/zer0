package com.zer0.slack;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.zer0.agent.CorrectionDetector;
import com.zer0.agent.Zer0Agent;
import com.zer0.config.Zer0Properties;
import com.zer0.log.ConversationLog;
import com.zer0.log.PendingCallLog;
import com.zer0.identity.Roles;
import com.zer0.mcp.AgentRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * What Zer0 does with a Slack event or button click: answer @mentions, DMs and follow-ups in threads it is already
 * in, and record 👍/👎 (forwarded to the agents that answered). Every question is logged.
 */
@Component
public class SlackHandler {

    private static final Logger log = LoggerFactory.getLogger(SlackHandler.class);
    static final String THINKING = "Thinking…";
    static final String HINT = "Hi! Ask me anything about smallTech — I'll check with tools0 and the rest of the Zer0 agents.";
    static final String NO_MODEL = "Zer0 has no AI model configured yet, so it cannot answer.";
    static final String OVER_BUDGET = "Zer0 has reached this month's spending limit, so it cannot answer until next month.";
    static final String APOLOGY = "Sorry, I couldn't finish that answer. Please try again in a moment.";
    static final long STATUS_INTERVAL_MS = 1500;
    private static final Pattern MENTION = Pattern.compile("<@[A-Z0-9]+(\\|[^>]*)?>");

    /** One question to answer. {@code replyThreadTs} is where the reply goes (null: top level of a DM). */
    record Question(String channel, String user, String text, String threadKey, String replyThreadTs, boolean dm,
            String teamId) {}

    private final SlackApi slack;
    private final AudienceBuilder audiences;
    private final ConversationLog conversations;
    private final Zer0Agent agent;
    private final AgentRegistry agents;
    private final Zer0Properties props;
    private final PendingCallLog pending;
    private final CorrectionDetector corrections;
    private final AskerAccess access;

    public SlackHandler(SlackApi slack, AudienceBuilder audiences, ConversationLog conversations, Zer0Agent agent,
            AgentRegistry agents, Zer0Properties props, PendingCallLog pending, CorrectionDetector corrections,
            AskerAccess access) {
        this.access = access;
        this.pending = pending;
        this.corrections = corrections;
        this.slack = slack;
        this.audiences = audiences;
        this.conversations = conversations;
        this.agent = agent;
        this.agents = agents;
        this.props = props;
    }

    // ---- events ----

    /** Handles one {@code event_callback} envelope. Returns when the reply is posted (or nothing was to be done). */
    public void event(JsonObject envelope) {
        JsonObject event = envelope.get("event") instanceof JsonObject e ? e : null;
        String team = text(envelope, "team_id") != null ? text(envelope, "team_id") : text(event, "team");
        Question q = event == null ? null : question(event, team);
        if (q != null) {
            answer(q);
        }
    }

    /** The question in an event, or null when Zer0 should stay quiet. */
    Question question(JsonObject event, String teamId) {
        String type = text(event, "type");
        if (text(event, "bot_id") != null || text(event, "subtype") != null) {
            return null;
        }
        String user = text(event, "user");
        String channel = text(event, "channel");
        String ts = text(event, "ts");
        if (user == null || channel == null || ts == null) {
            return null;
        }
        String bot;
        try {
            bot = slack.botUserId();
        } catch (RuntimeException e) {
            bot = null;
        }
        if (user.equals(bot)) {
            return null;
        }
        String threadTs = text(event, "thread_ts");
        String raw = text(event, "text") == null ? "" : text(event, "text");
        String clean = MENTION.matcher(raw).replaceAll(" ").replaceAll("\\s+", " ").strip();
        if ("app_mention".equals(type)) {
            String thread = threadTs != null ? threadTs : ts;
            return new Question(channel, user, clean, thread, thread, false, teamId);
        }
        if (!"message".equals(type)) {
            return null;
        }
        if ("im".equals(text(event, "channel_type"))) {
            // A DM: the whole DM is one conversation unless the message is in a thread.
            return new Question(channel, user, clean, threadTs != null ? threadTs : "", threadTs, true, teamId);
        }
        // A channel message without a mention (mentions come as app_mention): only a follow-up in a thread Zer0
        // already replied in.
        if (threadTs != null && (bot == null || !raw.contains("<@" + bot)) && conversations.exists(channel, threadTs)) {
            return new Question(channel, user, clean, threadTs, threadTs, false, teamId);
        }
        return null;
    }

    void answer(Question q) {
        long started = System.nanoTime();
        if (q.text().isEmpty()) {
            post(q, HINT);
            return;
        }
        String refusal = !props.model().configured() ? NO_MODEL
                : props.capped() && conversations.spentThisMonth().compareTo(props.monthlyBudgetUsd()) >= 0
                        ? OVER_BUDGET : null;
        AudienceBuilder.Result audience;
        if (refusal != null) {
            long conversation = conversations.conversation(q.channel(), q.threadKey(), q.dm(), q.dm() ? Boolean.TRUE : null);
            conversations.insertRefused(conversation, q.user(), q.text(), refusal);
            post(q, refusal);
            return;
        }
        // Who is asking: their tenant, linked Zer0 account and roles decide which agents are offered.
        AskerAccess.Asker asker = access.resolve(q.teamId(), q.user());
        String hint = access.linkHint(asker);
        if (hint != null) {
            try {
                slack.postEphemeral(q.channel(), q.replyThreadTs(), q.user(), hint);
            } catch (RuntimeException e) {
                log.debug("Sign-in hint not shown: {}", e.getMessage());
            }
        }
        // A follow-up in a thread where an agent answered may be a correction of that answer.
        long[] classifier = {0, 0};
        if (!q.threadKey().isEmpty() && handledAsCorrection(q, asker, classifier)) {
            return;
        }
        String statusTs;
        try {
            statusTs = slack.postMessage(q.channel(), q.replyThreadTs(), THINKING, null);
        } catch (RuntimeException e) {
            log.warn("Could not post in Slack, not answering: channel={} error={}", q.channel(), e.getMessage());
            return;
        }
        audience = audiences.build(q.channel(), q.user(), q.dm());
        long conversation = conversations.conversation(q.channel(), q.threadKey(), q.dm(), audience.channelPrivate());
        JsonObject where = new JsonObject();
        where.addProperty("channel_id", q.channel());
        where.addProperty("thread_ts", q.threadKey());
        where.addProperty("is_dm", q.dm());
        if (audience.channelPrivate() != null) {
            where.addProperty("channel_private", audience.channelPrivate());
        }
        java.util.Set<String> allowed = access.agents(asker);
        AgentRegistry.CallContext context = new AgentRegistry.CallContext(audience.toJson(), where, q.user(), allowed,
                access.identities(asker));
        Zer0Agent.Reply reply = agent.answer(q.text(), conversations.history(conversation, 10), context,
                throttled(q.channel(), statusTs));
        long turn = conversations.insert(conversation, q.user(), q.text(), reply);
        if (classifier[0] + classifier[1] > 0) {
            conversations.addCost(turn, classifier[0], classifier[1], props.model().cost(classifier[0], classifier[1]));
        }
        List<ReplyRenderer.Pending> waiting = new ArrayList<>();
        if (reply.outcome() == Zer0Agent.Outcome.REPLIED) {
            for (Zer0Agent.Proposal p : reply.proposals()) {
                waiting.add(new ReplyRenderer.Pending(pending.insert(turn, q.user(), p), p.summary()));
            }
        }
        boolean shown = reply.outcome() == Zer0Agent.Outcome.REPLIED && show(q.channel(), statusTs, reply, turn, waiting);
        if (!shown) {
            try {
                slack.updateMessage(q.channel(), statusTs, APOLOGY, null);
            } catch (RuntimeException e) {
                log.warn("Apology could not be shown: channel={} error={}", q.channel(), e.getMessage());
            }
        }
        conversations.setReplyTs(turn, statusTs);
        long ms = (System.nanoTime() - started) / 1_000_000;
        conversations.setDuration(turn, ms);
        log.info("Answered: turn={} outcome={} steps={} tools={} inputTokens={} outputTokens={} costUsd={} "
                        + "agentCostUsd={} audience={} ms={} sub={} tenant={} agents={} error={}", turn, reply.outcome(),
                reply.steps(), reply.tools().size(), reply.inputTokens(), reply.outputTokens(), reply.costUsd(),
                reply.agentCostUsd(), audience.members().size(), ms,
                asker.user() == null ? null : asker.user().id(), asker.tenant(), allowed, reply.error());
    }

    /**
     * True when the message corrected an earlier answer and was forwarded to the agent that gave it. The classifier's
     * tokens are put in {@code spent} (input, output) for the caller to add to the turn when it is not a correction.
     */
    private boolean handledAsCorrection(Question q, AskerAccess.Asker asker, long[] spent) {
        var last = conversations.latestAgentTurn(q.channel(), q.threadKey());
        if (last.isEmpty()) {
            return false;
        }
        var turn = last.get();
        CorrectionDetector.Result verdict = corrections.check(turn.question(), turn.reply(), q.text());
        if (verdict == null) {
            return false;
        }
        spent[0] = verdict.inputTokens();
        spent[1] = verdict.outputTokens();
        if (verdict.correction() == null) {
            return false;
        }
        var interaction = turn.interactions().get(turn.interactions().size() - 1);
        String name = null;
        try {
            name = slack.user(q.user()).name();
        } catch (RuntimeException e) {
            log.debug("Correction author name not found: {}", e.getMessage());
        }
        JsonObject args = new JsonObject();
        args.addProperty("interaction_id", interaction.interactionId());
        args.addProperty("author_slack_id", q.user());
        args.addProperty("author_name", name == null ? q.user() : name);
        args.addProperty("correction", verdict.correction());
        String ack = "Thanks — I've sent that correction for review.";
        String identity = access.identity(asker, interaction.server());
        try {
            if (identity == null && asker.enforced()) {
                // Roles decide here: nothing is sent to an agent without saying who is asking.
                throw new IllegalStateException("no identity for " + interaction.server());
            }
            agents.callDirect(interaction.server(), "submit_correction", args, identity);
        } catch (RuntimeException e) {
            log.warn("Correction could not be forwarded to {}: {}", interaction.server(), e.getMessage());
            ack = "Sorry, I couldn't send that correction just now. Please try again in a moment.";
        }
        conversations.insertCorrection(turn.conversationId(), q.user(), q.text(), ack, spent[0], spent[1],
                props.model().cost(spent[0], spent[1]));
        post(q, ack);
        return true;
    }

    private boolean show(String channel, String ts, Zer0Agent.Reply reply, long turn,
            List<ReplyRenderer.Pending> waiting) {
        try {
            slack.updateMessage(channel, ts, fallback(reply.text()), ReplyRenderer.render(reply.text(), reply.sources(),
                    turn, reply.staleWarning(), waiting));
            return true;
        } catch (RuntimeException e) {
            log.warn("Reply layout rejected, sending plain text: channel={} error={}", channel, e.getMessage());
            try {
                slack.updateMessage(channel, ts, fallback(reply.text()), null);
                return true;
            } catch (RuntimeException e2) {
                log.warn("Reply could not be shown: channel={} error={}", channel, e2.getMessage());
                return false;
            }
        }
    }

    private static String fallback(String text) {
        return text.length() <= 3900 ? text : text.substring(0, 3899) + "…";
    }

    private void post(Question q, String text) {
        try {
            slack.postMessage(q.channel(), q.replyThreadTs(), text, null);
        } catch (RuntimeException e) {
            log.warn("Could not post in Slack: channel={} error={}", q.channel(), e.getMessage());
        }
    }

    /** Status updates for the waiting person, at most one every 1.5 s. Failures are ignored. */
    private Zer0Agent.Progress throttled(String channel, String ts) {
        long[] last = {0};
        return text -> {
            long now = System.nanoTime();
            if (now - last[0] < STATUS_INTERVAL_MS * 1_000_000) {
                return;
            }
            last[0] = now;
            try {
                slack.updateMessage(channel, ts, ReplyRenderer.escape(text), null);
            } catch (RuntimeException e) {
                log.debug("Status update failed: {}", e.getMessage());
            }
        };
    }

    // ---- button clicks ----

    /** Handles a {@code block_actions} payload: the feedback buttons and Confirm / Cancel. */
    public void interaction(JsonObject payload) {
        if (!"block_actions".equals(text(payload, "type")) || !(payload.get("actions") instanceof JsonArray actions)
                || actions.isEmpty() || !(actions.get(0) instanceof JsonObject action)) {
            return;
        }
        String actionId = text(action, "action_id");
        if (ReplyRenderer.CONFIRM.equals(actionId) || ReplyRenderer.CANCEL.equals(actionId)) {
            decide(payload, action, ReplyRenderer.CONFIRM.equals(actionId));
            return;
        }
        String rating = ReplyRenderer.FEEDBACK_UP.equals(actionId) ? "up"
                : ReplyRenderer.FEEDBACK_DOWN.equals(actionId) ? "down" : null;
        String user = payload.get("user") instanceof JsonObject u ? text(u, "id") : null;
        String channel = payload.get("channel") instanceof JsonObject c ? text(c, "id") : null;
        if (rating == null || user == null) {
            return;
        }
        long turnId;
        try {
            turnId = Long.parseLong(text(action, "value"));
        } catch (RuntimeException e) {
            return;
        }
        if (!conversations.feedback(turnId, user, rating)) {
            return;
        }
        AskerAccess.Asker rater = access.resolve(team(payload), user);
        conversations.turn(turnId).ifPresent(t -> t.interactions().forEach(i -> {
            JsonObject args = new JsonObject();
            args.addProperty("interaction_id", i.interactionId());
            args.addProperty("slack_user_id", user);
            args.addProperty("rating", rating);
            String identity = access.identity(rater, i.server());
            if (identity == null && rater.enforced()) {
                log.info("Feedback not forwarded to {}: the rater has no identity for it", i.server());
                return;
            }
            try {
                agents.callDirect(i.server(), "record_feedback", args, identity);
            } catch (RuntimeException e) {
                log.warn("Feedback could not be forwarded to {}: {}", i.server(), e.getMessage());
            }
        }));
        if (channel != null) {
            String threadTs = payload.get("container") instanceof JsonObject c ? text(c, "thread_ts") : null;
            try {
                slack.postEphemeral(channel, threadTs, user, "up".equals(rating)
                        ? "Thanks — glad that helped." : "Thanks for telling me. I've passed it on so the answer can be improved.");
            } catch (RuntimeException e) {
                log.debug("Feedback thanks not shown: {}", e.getMessage());
            }
        }
    }

    // ---- confirmation ----

    private void decide(JsonObject payload, JsonObject action, boolean confirm) {
        String user = payload.get("user") instanceof JsonObject u ? text(u, "id") : null;
        String channel = payload.get("channel") instanceof JsonObject c ? text(c, "id") : null;
        JsonObject container = payload.get("container") instanceof JsonObject c ? c : null;
        String threadTs = text(container, "thread_ts") != null ? text(container, "thread_ts") : text(container, "message_ts");
        long id;
        try {
            id = Long.parseLong(text(action, "value"));
        } catch (RuntimeException e) {
            return;
        }
        if (user == null || channel == null) {
            return;
        }
        var found = pending.find(id);
        if (found.isEmpty()) {
            return;
        }
        var call = found.get();
        if (!call.requestedBy().equals(user)) {
            ephemeral(channel, threadTs, user, "Only <@" + call.requestedBy() + "> can " + (confirm ? "confirm" : "cancel")
                    + " this.");
            return;
        }
        if (!pending.claim(id, confirm ? "RUNNING" : "CANCELLED")) {
            // Not claimable: it expired, or was already decided (a double click).
            boolean expired = pending.expire(id) || "EXPIRED".equals(pending.find(id).map(PendingCallLog.Pending::status).orElse(""));
            ephemeral(channel, threadTs, user, expired ? "This request expired. Ask me again if you still want it done."
                    : "This was already handled.");
            return;
        }
        if (!confirm) {
            ephemeral(channel, threadTs, user, "Cancelled.");
            return;
        }
        String message;
        AskerAccess.Asker asker = access.resolve(team(payload), user);
        String identity = access.identity(asker, call.server());
        // The role is checked again now: access may have changed since the proposal. A change needs editor.
        if (asker.enforced() && (identity == null || !Roles.atLeast(asker.roles().get(call.server()), "editor"))) {
            String reason = "You need editor access to " + call.server() + " for this. Ask a Zer0 admin.";
            pending.finish(id, false, null, reason);
            ephemeral(channel, threadTs, user, "❌ Couldn't do it: " + ReplyRenderer.escape(reason));
            return;
        }
        try {
            McpResultView done = view(agents.callDirect(call.server(), call.tool(), call.arguments(), identity));
            if (done.error() == null) {
                pending.finish(id, true, done.url(), null);
                message = "✅ Done: " + done.link();
            } else {
                pending.finish(id, false, null, done.error());
                message = "❌ Couldn't do it: " + ReplyRenderer.escape(done.error());
            }
        } catch (RuntimeException e) {
            log.warn("Confirmed call failed: pending={} error={}", id, e.getMessage());
            pending.finish(id, false, null, call.server() + " could not be reached right now.");
            message = "❌ Couldn't do it: " + ReplyRenderer.escape(call.server() + " could not be reached right now.");
        }
        try {
            slack.postMessage(channel, threadTs, message, null);
        } catch (RuntimeException e) {
            log.warn("Outcome could not be posted: channel={} error={}", channel, e.getMessage());
        }
    }

    private record McpResultView(String error, String url, String link) {}

    private static McpResultView view(com.zer0.mcp.McpClient.Result result) {
        if (result.isError()) {
            String err = text(result.structured(), "error") != null ? text(result.structured(), "error")
                    : text(result.structured(), "message") != null ? text(result.structured(), "message")
                    : result.text() == null || result.text().isBlank() ? "the tool reported an error" : result.text();
            return new McpResultView(err.length() > 300 ? err.substring(0, 299) + "…" : err, null, null);
        }
        JsonObject s = result.structured();
        String url = text(s, "url");
        String label = text(s, "identifier") != null ? text(s, "identifier") : text(s, "title");
        if (label == null) {
            label = "the action";
        }
        String safe = ReplyRenderer.escape(label).replace("|", "¦");
        String link = url != null && url.startsWith("http")
                ? "<" + url.replace("|", "%7C").replace(">", "%3E") + "|" + safe + ">" : safe;
        return new McpResultView(null, url, link);
    }

    private void ephemeral(String channel, String threadTs, String user, String text) {
        try {
            slack.postEphemeral(channel, threadTs, user, text);
        } catch (RuntimeException e) {
            log.debug("Ephemeral message not shown: {}", e.getMessage());
        }
    }

    /** The workspace of an interaction payload. */
    static String team(JsonObject payload) {
        if (payload.get("team") instanceof JsonObject t && text(t, "id") != null) {
            return text(t, "id");
        }
        return payload.get("user") instanceof JsonObject u ? text(u, "team_id") : null;
    }

    static String text(JsonObject o, String field) {
        JsonElement e = o == null ? null : o.get(field);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }
}
