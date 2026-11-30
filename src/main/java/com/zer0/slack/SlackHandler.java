package com.zer0.slack;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.zer0.agent.Zer0Agent;
import com.zer0.config.Zer0Properties;
import com.zer0.log.ConversationLog;
import com.zer0.mcp.AgentRegistry;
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
    record Question(String channel, String user, String text, String threadKey, String replyThreadTs, boolean dm) {}

    private final SlackApi slack;
    private final AudienceBuilder audiences;
    private final ConversationLog conversations;
    private final Zer0Agent agent;
    private final AgentRegistry agents;
    private final Zer0Properties props;

    public SlackHandler(SlackApi slack, AudienceBuilder audiences, ConversationLog conversations, Zer0Agent agent,
            AgentRegistry agents, Zer0Properties props) {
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
        Question q = event == null ? null : question(event);
        if (q != null) {
            answer(q);
        }
    }

    /** The question in an event, or null when Zer0 should stay quiet. */
    Question question(JsonObject event) {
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
            return new Question(channel, user, clean, thread, thread, false);
        }
        if (!"message".equals(type)) {
            return null;
        }
        if ("im".equals(text(event, "channel_type"))) {
            // A DM: the whole DM is one conversation unless the message is in a thread.
            return new Question(channel, user, clean, threadTs != null ? threadTs : "", threadTs, true);
        }
        // A channel message without a mention (mentions come as app_mention): only a follow-up in a thread Zer0
        // already replied in.
        if (threadTs != null && (bot == null || !raw.contains("<@" + bot)) && conversations.exists(channel, threadTs)) {
            return new Question(channel, user, clean, threadTs, threadTs, false);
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
        AgentRegistry.CallContext context = new AgentRegistry.CallContext(audience.toJson(), where, q.user());
        Zer0Agent.Reply reply = agent.answer(q.text(), conversations.history(conversation, 10), context,
                throttled(q.channel(), statusTs));
        long turn = conversations.insert(conversation, q.user(), q.text(), reply);
        boolean shown = reply.outcome() == Zer0Agent.Outcome.REPLIED && show(q.channel(), statusTs, reply, turn);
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
                        + "agentCostUsd={} audience={} ms={} error={}", turn, reply.outcome(), reply.steps(),
                reply.tools().size(), reply.inputTokens(), reply.outputTokens(), reply.costUsd(), reply.agentCostUsd(),
                audience.members().size(), ms, reply.error());
    }

    private boolean show(String channel, String ts, Zer0Agent.Reply reply, long turn) {
        try {
            slack.updateMessage(channel, ts, fallback(reply.text()), ReplyRenderer.render(reply.text(), reply.sources(), turn));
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

    /** Handles a {@code block_actions} payload: the feedback buttons. */
    public void interaction(JsonObject payload) {
        if (!"block_actions".equals(text(payload, "type")) || !(payload.get("actions") instanceof JsonArray actions)
                || actions.isEmpty() || !(actions.get(0) instanceof JsonObject action)) {
            return;
        }
        String actionId = text(action, "action_id");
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
        conversations.turn(turnId).ifPresent(t -> t.interactions().forEach(i -> {
            JsonObject args = new JsonObject();
            args.addProperty("interaction_id", i.interactionId());
            args.addProperty("slack_user_id", user);
            args.addProperty("rating", rating);
            try {
                agents.callDirect(i.server(), "record_feedback", args);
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

    static String text(JsonObject o, String field) {
        JsonElement e = o == null ? null : o.get(field);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }
}
