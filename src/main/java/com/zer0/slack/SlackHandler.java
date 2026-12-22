package com.zer0.slack;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.zer0.agent.AddressClassifier;
import com.zer0.agent.CorrectionDetector;
import com.zer0.agent.Zer0Agent;
import com.zer0.config.Zer0Properties;
import com.zer0.log.ConversationLog;
import com.zer0.log.PendingCallLog;
import com.zer0.identity.Roles;
import com.zer0.mcp.AgentRegistry;
import com.zer0.memory.Backfill;
import com.zer0.memory.ChannelBriefs;
import com.zer0.memory.ChannelFeedback;
import com.zer0.memory.ChannelMessages;
import com.zer0.proactive.ProactiveReplies;
import com.zer0.proactive.TrackedItems;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * What Zer0 does with a Slack event or button click: answer @mentions, DMs and follow-ups in threads it is already
 * in, and record 👍/👎 (forwarded to the agents that answered). Every question is logged.
 *
 * <p>Channel memory (Phase 8): every channel message event is stored ({@link ChannelMessages}; edits applied,
 * deletes removed) before Zer0 decides whether it is addressed; a store failure is logged and never stops the reply.
 * DMs are never stored there (DM memory is the logged turns and the DM brief). When Zer0 joins a channel it reads
 * back the last 30 days ({@link Backfill}); reactions on its messages go to {@link ChannelFeedback}; every answer gets
 * the channel's brief (or the DM brief) and the thread's stored messages ({@link Zer0Agent.Memory}).
 *
 * <p>Proactive input (Phase 9): a stored person's channel message that Zer0 decided to stay SILENT on is offered to
 * {@link ProactiveReplies} (only after that decision, on the event's own worker, so it never delays or changes an
 * addressed reply). A result is posted as a thread reply and logged as a {@code PROACTIVE} turn. Links that small
 * writes and confirmed actions return (Linear, Trello, sales0, Google) are watched in their thread via
 * {@link TrackedItems}, with the asker as owner.
 */
@Component
public class SlackHandler {

    private static final Logger log = LoggerFactory.getLogger(SlackHandler.class);
    static final String THINKING = "Thinking…";
    /** The question for a bare "@Zer0" in a thread: the thread lines in the background say what is waiting. */
    static final String BARE_MENTION = "(They tagged you in this thread without a message.) Answer the latest "
            + "question or request in this thread that is meant for you and has not been answered yet. If there is "
            + "none, ask in one line what they need.";
    static final String HINT = "Hi! Ask me anything about smallTech — I'll check with tools0 and the rest of the Zer0 agents.";
    static final String NO_MODEL = "Zer0 has no AI model configured yet, so it cannot answer.";
    static final String OVER_BUDGET = "Zer0 has reached this month's spending limit, so it cannot answer until next month.";
    static final String APOLOGY = "Sorry, I couldn't finish that answer. Please try again in a moment.";
    static final String INTRO = "Hi, I'm Zer0. Ask me by @mentioning me or starting with “Zer0,”. Say “Zer0, quiet "
            + "here” to keep me out of a thread.";
    static final String QUIET_THREAD = "OK, I'll stay quiet in this thread unless someone asks me directly.";
    static final String QUIET_CHANNEL = "OK, I'll stay quiet in this channel unless someone asks me directly.";
    static final String UNQUIET_ACK = "OK, I'll chip in here again when it helps.";
    static final String OFF_NOTE = "An admin has switched me off in this channel.";
    static final String DM_QUIET = "I only reply in DMs when you write to me.";
    /** At most one status update a second (spec/slack-teammate.md › "Live progress line"). */
    static final long STATUS_INTERVAL_MS = 1000;
    /** Thread messages the judgement sees. */
    static final int THREAD_LINES = 8;
    /** Stored thread messages an answer gets as memory (spec/agent.md › "(b) Channel briefs": at most 20). */
    static final int MEMORY_THREAD_LINES = 20;
    private static final Pattern MENTION = Pattern.compile("<@[A-Z0-9]+(\\|[^>]*)?>");
    private static final Pattern MENTION_ID = Pattern.compile("<@([A-Z0-9]+)(?:\\|[^>]*)?>");

    /** One question to answer. {@code replyThreadTs} is where the reply goes (null: top level of a DM). */
    record Question(String channel, String user, String text, String threadKey, String replyThreadTs, boolean dm,
            String teamId, String ts) {}

    private final SlackApi slack;
    private final AudienceBuilder audiences;
    private final ConversationLog conversations;
    private final Zer0Agent agent;
    private final AgentRegistry agents;
    private final Zer0Properties props;
    private final PendingCallLog pending;
    private final CorrectionDetector corrections;
    private final AskerAccess access;
    private final ChannelSettings settings;
    private final AddressClassifier classifier;
    private final ChannelMessages messages;
    private final Backfill backfill;
    private final ChannelBriefs briefs;
    private final ChannelFeedback feedback;
    private final ProactiveReplies proactive;
    private final TrackedItems tracked;
    private final AgentOrigins origins;
    private final NotifyActions notifyActions;

    public SlackHandler(SlackApi slack, AudienceBuilder audiences, ConversationLog conversations, Zer0Agent agent,
            AgentRegistry agents, Zer0Properties props, PendingCallLog pending, CorrectionDetector corrections,
            AskerAccess access, ChannelSettings settings, AddressClassifier classifier, ChannelMessages messages,
            Backfill backfill, ChannelBriefs briefs, ChannelFeedback feedback, ProactiveReplies proactive,
            TrackedItems tracked, AgentOrigins origins, NotifyActions notifyActions) {
        this.notifyActions = notifyActions;
        this.origins = origins;
        this.proactive = proactive;
        this.tracked = tracked;
        this.messages = messages;
        this.backfill = backfill;
        this.briefs = briefs;
        this.feedback = feedback;
        this.settings = settings;
        this.classifier = classifier;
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
        if (event == null) {
            return;
        }
        String team = text(envelope, "team_id") != null ? text(envelope, "team_id") : text(event, "team");
        String type = text(event, "type");
        // Stored first, whatever Zer0 then decides (and even when it says nothing).
        boolean stored = remember(event, type);
        if ("member_joined_channel".equals(type)) {
            joined(event, team);
            return;
        }
        if ("reaction_added".equals(type) || "reaction_removed".equals(type)) {
            reacted(event, "reaction_added".equals(type));
            return;
        }
        Incoming in = incoming(event, team);
        if (in != null) {
            handle(in, stored);
        }
    }

    /**
     * Stores a channel message event in channel memory: a new message (an @mention's {@code app_mention} and its
     * {@code message} copy are one row), an edit ({@code message_changed}) or a delete ({@code message_deleted}). Bot,
     * app and system messages are stored as noise. DMs are never stored. Never throws and never posts: a failure only
     * costs that message its memory. True when a new message was stored (not an edit, a delete or a failure).
     */
    boolean remember(JsonObject event, String type) {
        if (!"message".equals(type) && !"app_mention".equals(type)) {
            return false;
        }
        String channel = text(event, "channel");
        if ("im".equals(text(event, "channel_type")) || ChannelMessages.isDm(channel)) {
            return false;
        }
        try {
            String subtype = text(event, "subtype");
            if ("message_deleted".equals(subtype)) {
                String deleted = text(event, "deleted_ts");
                if (deleted == null && event.get("previous_message") instanceof JsonObject prev) {
                    deleted = text(prev, "ts");
                }
                messages.delete(channel, deleted);
                return false;
            }
            if ("message_changed".equals(subtype)) {
                if (event.get("message") instanceof JsonObject m && text(m, "ts") != null) {
                    String body = text(m, "text") == null ? "" : text(m, "text");
                    if (!messages.edit(channel, text(m, "ts"), body)) {
                        // An edit of a message from before Zer0 was here: kept as it is now.
                        messages.store(new ChannelMessages.Message(channel, text(m, "ts"), text(m, "thread_ts"),
                                text(m, "user"), text(m, "bot_id"), text(m, "subtype"), body));
                    }
                }
                return false;
            }
            if (event.get("hidden") instanceof JsonElement h && h.isJsonPrimitive() && h.getAsBoolean()) {
                return false; // Slack's hidden bookkeeping events (message_replied, …) carry no new message
            }
            messages.store(new ChannelMessages.Message(channel, text(event, "ts"), text(event, "thread_ts"),
                    text(event, "user"), text(event, "bot_id"), subtype, text(event, "text")));
            return true;
        } catch (RuntimeException e) {
            log.warn("Message not stored: channel={} error={}", channel, e.toString());
            return false;
        }
    }

    /** A reaction added or removed: feedback when it is on one of Zer0's messages. */
    private void reacted(JsonObject event, boolean added) {
        JsonObject item = event.get("item") instanceof JsonObject i ? i : null;
        if (item == null || !"message".equals(text(item, "type"))) {
            return;
        }
        String bot;
        try {
            bot = slack.botUserId();
        } catch (RuntimeException e) {
            log.info("Reaction not handled: bot user unknown ({})", e.getMessage());
            return;
        }
        String channel = text(item, "channel");
        String ts = text(item, "ts");
        String itemUser = text(event, "item_user");
        String user = text(event, "user");
        String reaction = text(event, "reaction");
        if (added) {
            feedback.added(channel, ts, itemUser, user, reaction, bot);
        } else {
            feedback.removed(channel, ts, itemUser, user, reaction, bot);
        }
    }

    /**
     * A message Zer0 may have to decide on. {@code thread} is the thread it is in (null at top level); {@code bot} is
     * Zer0's bot user id (null when Slack could not say).
     */
    record Incoming(String type, String channel, String user, String ts, String thread, String raw, boolean dm,
            String teamId, String bot) {
        /** Where a reply goes and the conversation key: the thread, or the message itself at top level. */
        String threadKey() {
            return thread != null ? thread : ts;
        }

        boolean mentioned() {
            return mentions(raw, bot);
        }
    }

    /** The message in an event, or null when it is never for Zer0 (rule 1: bots, Zer0 itself, system messages). */
    Incoming incoming(JsonObject event, String teamId) {
        String type = text(event, "type");
        if (!"app_mention".equals(type) && !"message".equals(type)) {
            return null;
        }
        String subtype = text(event, "subtype");
        if (text(event, "bot_id") != null || (subtype != null && !"thread_broadcast".equals(subtype))) {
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
        String thread = threadTs != null && !threadTs.equals(ts) ? threadTs : null;
        String raw = text(event, "text") == null ? "" : text(event, "text");
        boolean dm = "message".equals(type) && "im".equals(text(event, "channel_type"));
        // Slack sends a channel message that mentions Zer0 twice: the app_mention copy is the one decided on.
        if ("message".equals(type) && !dm && mentions(raw, bot)) {
            return null;
        }
        return new Incoming(type, channel, user, ts, thread, raw, dm, teamId, bot);
    }

    /** True when {@code raw} @mentions exactly {@code bot} ("<@U1>" or "<@U1|name>", not "<@U12>"), as Addressing does. */
    static boolean mentions(String raw, String bot) {
        return bot != null && !bot.isEmpty() && raw != null
                && (raw.contains("<@" + bot + ">") || raw.contains("<@" + bot + "|"));
    }

    /**
     * Is it for Zer0? (spec/architecture.md, request flow step 3) Then acts on the decision. {@code stored}: the
     * message is in channel memory (only then may a silent decision lead to an unasked reply).
     */
    void handle(Incoming in, boolean stored) {
        if (in.dm()) {
            dm(in);
            return;
        }
        boolean mentioned = in.mentioned();
        // Zer0's thread: one Zer0 has posted anywhere in (SMA-247): an answer, its roundup as the parent, an unasked
        // reply. Slack's copy of the thread is read for every thread message, so all of those count.
        List<SlackApi.Message> replies = null;
        boolean repliesFailed = false;
        boolean zer0Posted = false;
        java.util.Optional<String> lastAsker = in.thread() != null
                ? conversations.lastReplyAsker(in.channel(), in.thread()) : java.util.Optional.empty();
        if (in.thread() != null) {
            try {
                List<SlackApi.Message> all = slack.threadReplies(in.channel(), in.thread(), 0);
                zer0Posted = in.bot() != null && all.stream().anyMatch(m -> in.bot().equals(m.user()));
                replies = earlier(in, all);
            } catch (RuntimeException e) {
                repliesFailed = true;
                log.info("Thread not read, deciding without it: channel={} error={}", in.channel(), e.getMessage());
            }
        }
        boolean zer0Thread = in.thread() != null && (lastAsker.isPresent() || zer0Posted);
        boolean follows;
        if (replies != null && !repliesFailed) {
            SlackApi.Message previous = replies.isEmpty() ? null : replies.get(replies.size() - 1);
            follows = previous != null && in.bot() != null && in.bot().equals(previous.user())
                    && lastAsker.map(in.user()::equals).orElse(false);
        } else {
            follows = lastAsker.map(in.user()::equals).orElse(false);
        }
        String mode = settings.mode(in.channel());
        boolean threadQuiet = in.thread() != null && settings.threadQuiet(in.channel(), in.thread());
        Addressing.Decision decision = Addressing.decide(new Addressing.Input(in.type(), false,
                in.bot() == null ? "" : in.bot(), in.raw(), in.thread() != null, zer0Thread, follows, mode,
                threadQuiet));
        // In Zer0's reach: it mentions Zer0 (by @mention or by name) or is in a thread Zer0 has posted in.
        boolean inReach = mentioned || decision.mentioned() || zer0Thread;
        if (inReach) {
            touch(in.channel(), in.teamId());
        }
        Addressing.Action action = decision.action();
        long[] judged = {0, 0};
        String reason = null;
        if (action == Addressing.Action.JUDGE) {
            AddressClassifier.Verdict verdict = judge(in, replies == null ? List.of() : replies, decision.mentioned());
            judged[0] = verdict.inputTokens();
            judged[1] = verdict.outputTokens();
            reason = verdict.reason();
            action = "reply".equals(verdict.action()) ? Addressing.Action.REPLY
                    : decision.mentioned() ? Addressing.Action.EYES : Addressing.Action.SILENT;
        }
        log.info("Addressing: channel={} thread={} user={} rule={} action={} mentioned={} zer0Thread={} judged={} "
                        + "reason={}", in.channel(), in.threadKey(), in.user(), decision.rule(), action,
                decision.mentioned(), zer0Thread, decision.action() == Addressing.Action.JUDGE, reason);
        String clean = clean(in.raw());
        if (action == Addressing.Action.REPLY && clean.isEmpty() && in.thread() != null) {
            clean = BARE_MENTION; // "@Zer0" alone in a thread: answer what the thread is waiting on (SMA-247)
        }
        switch (action) {
            case REPLY -> answer(new Question(in.channel(), in.user(), clean, in.threadKey(), in.threadKey(), false,
                    in.teamId(), in.ts()), judged);
            case HINT -> post(in.channel(), in.threadKey(), HINT);
            case EYES -> {
                try {
                    slack.addReaction(in.channel(), in.ts(), "eyes");
                } catch (RuntimeException e) {
                    log.warn("👀 not added: channel={} error={}", in.channel(), e.getMessage());
                }
                decided(in, clean, "EYES", judged);
            }
            case QUIET, UNQUIET -> {
                boolean quiet = action == Addressing.Action.QUIET;
                String ack;
                if (decision.channelScope() || in.thread() == null) {
                    settings.setMode(in.channel(), quiet ? ChannelSettings.QUIET : ChannelSettings.ON, in.user());
                    ack = quiet ? QUIET_CHANNEL : UNQUIET_ACK;
                } else {
                    settings.setThreadQuiet(in.channel(), in.thread(), quiet, in.user());
                    if (!quiet && ChannelSettings.QUIET.equals(mode)) {
                        // "speak up here" in a thread of a quiet channel: the person means this channel.
                        settings.setMode(in.channel(), ChannelSettings.ON, in.user());
                    }
                    ack = quiet ? QUIET_THREAD : UNQUIET_ACK;
                }
                post(in.channel(), in.threadKey(), ack);
                decided(in, clean, "QUIET", judged);
            }
            case OFF -> {
                if (decision.mentioned()) {
                    ephemeral(in.channel(), in.thread(), in.user(), OFF_NOTE);
                }
                if (inReach) {
                    decided(in, clean, "OFF", judged);
                }
            }
            default -> {
                // SILENT: logged when the message was in Zer0's reach, so the owner can audit manners.
                if (inReach || judged[0] + judged[1] > 0) {
                    decided(in, clean, "SILENT", judged);
                }
                if (stored && action == Addressing.Action.SILENT) {
                    offerProactive(in, decision.mentioned());
                }
            }
        }
    }

    /**
     * Offers a message Zer0 stays silent on to {@link ProactiveReplies} (spec/slack-teammate.md › "Proactive input").
     * Runs after the decision was acted on and logged, on this event's worker: it never delays or changes a reply,
     * and it never throws. First a check without an identity (cheap, no model call: noise, addressing, the concrete
     * hook); only a message that would need a person to read as costs the Slack profile and memory look-ups. A result
     * is posted as a reply in its thread and logged as a {@code PROACTIVE} turn (cost 0: the spend is in
     * background_spend).
     */
    void offerProactive(Incoming in, boolean mentioned) {
        if (proactive == null || in.dm()) {
            return;
        }
        try {
            ProactiveReplies.Candidate bare = candidate(in, mentioned, null, null, null);
            // The pre-check logs nothing itself: only the final decision is logged.
            String pre = proactive.precheck(bare);
            if (!ProactiveReplies.NO_IDENTITY.equals(pre)) {
                proactive.logDecision(bare, pre);
                return; // skipped before any identity was needed (no hook, addressed, ...): nothing to look up
            }
            AskerAccess.Asker asker = access.resolve(in.teamId(), in.user());
            if (asker.user() == null) {
                proactive.logDecision(bare, ProactiveReplies.NO_IDENTITY);
                return; // not linked: Zer0 does not read as someone who has not connected their account
            }
            AudienceBuilder.Result audience = audiences.build(in.channel(), in.user(), false);
            JsonObject where = new JsonObject();
            where.addProperty("channel_id", in.channel());
            where.addProperty("thread_ts", in.threadKey());
            where.addProperty("is_dm", false);
            if (audience.channelPrivate() != null) {
                where.addProperty("channel_private", audience.channelPrivate());
            }
            AgentRegistry.CallContext context = new AgentRegistry.CallContext(audience.toJson(), where, in.user(),
                    access.agents(asker), access.identities(asker), AskerAccess.describe(asker));
            Zer0Agent.Memory memory = memory(new Question(in.channel(), in.user(), clean(in.raw()), in.threadKey(),
                    in.threadKey(), false, in.teamId(), in.ts()));
            String name = asker.slackName();
            ProactiveReplies.Decision d = proactive.decide(candidate(in, mentioned, name, memory, context));
            if (d.result() != null) {
                postProactive(in, d.result(), audience.channelPrivate());
            }
        } catch (RuntimeException e) {
            log.warn("Proactive check failed: channel={} error={}", in.channel(), e.toString());
        }
    }

    private ProactiveReplies.Candidate candidate(Incoming in, boolean mentioned, String authorName,
            Zer0Agent.Memory memory, AgentRegistry.CallContext context) {
        // A thread_broadcast counts as a normal thread message (rule 1); bots and system messages never get here.
        return new ProactiveReplies.Candidate(in.channel(), in.thread(), in.ts(), in.user(), null, null, authorName,
                in.raw(), mentioned, memory, context);
    }

    /** Posts an unasked reply in its thread and logs it as a PROACTIVE turn. A failed post logs nothing. */
    private void postProactive(Incoming in, ProactiveReplies.Result r, Boolean channelPrivate) {
        String ts;
        try {
            ts = slack.postMessage(r.channelId(), r.threadTs(), fallback(r.text()), null);
        } catch (RuntimeException e) {
            log.warn("Unasked reply not posted: channel={} error={}", r.channelId(), e.getMessage());
            return;
        }
        try {
            long conversation = conversations.conversation(r.channelId(), r.threadTs(), false, channelPrivate);
            long turn = conversations.insertProactive(conversation, in.user(), clean(in.raw()), r.text(), ts,
                    r.lookup() == null ? List.of() : r.lookup().tools());
            log.info("Unasked reply posted: turn={} channel={} thread={} kind={} link={}", turn, r.channelId(),
                    r.threadTs(), r.kind(), r.link());
        } catch (RuntimeException e) {
            log.warn("Unasked reply not logged: channel={} error={}", r.channelId(), e.getMessage());
        }
    }

    /**
     * Remembers where work an agent's start tool began was asked for (channel, thread, asker), so the agent's later
     * notification about it is posted there (AgentNotifier). Nothing is recorded without a ref or a known asker.
     */
    private void recordOrigin(String agent, String ref, AskerAccess.Asker asker, String team, String channel,
            String threadKey) {
        if (origins == null || ref == null || asker == null || asker.tenant() == null || asker.slackUserId() == null
                || team == null || channel == null) {
            return;
        }
        origins.record(new AgentOrigins.Origin(agent, ref, asker.tenant(), team, channel,
                threadKey == null ? "" : threadKey, asker.slackUserId()));
    }

    /**
     * Watches what Zer0 created in a channel thread (a small write's or a confirmed action's link to a Linear issue,
     * Trello card, sales0 company or Google file), with the asker as owner. DMs and other links are left out; a failure
     * is logged and changes nothing else.
     */
    private void trackCreated(String channel, String threadTs, String owner, String url) {
        if (tracked == null || url == null || channel == null || threadTs == null || threadTs.isEmpty()
                || ChannelMessages.isDm(channel)) {
            return;
        }
        try {
            for (TrackedItems.Ref ref : TrackedItems.refsIn(url)) {
                tracked.track(ref.kind(), ref.ref(), ref.url(), channel, threadTs, owner);
                log.info("Tracking created item: kind={} ref={} channel={} thread={}", ref.kind(), ref.ref(), channel,
                        threadTs);
            }
        } catch (RuntimeException e) {
            log.warn("Created item not tracked: channel={} error={}", channel, e.toString());
        }
    }

    /** A DM is never judged: every message gets a reply; quiet commands only get the DM note. */
    private void dm(Incoming in) {
        Addressing.Decision decision = Addressing.decide(new Addressing.Input(in.type(), true,
                in.bot() == null ? "" : in.bot(), in.raw(), in.thread() != null, false, false, ChannelSettings.ON,
                false));
        String clean = clean(in.raw());
        if (decision.action() == Addressing.Action.QUIET || decision.action() == Addressing.Action.UNQUIET) {
            post(in.channel(), in.thread(), DM_QUIET);
            return;
        }
        // A DM: the whole DM is one conversation unless the message is in a thread.
        answer(new Question(in.channel(), in.user(), clean, in.thread() != null ? in.thread() : "", in.thread(), true,
                in.teamId(), in.ts()), new long[] {0, 0});
    }

    /**
     * Zer0 was added to a channel: one intro line, once per channel ever, never in an Off channel; then the last 30
     * days are read back into channel memory. The read-back runs here, on the event's worker thread while Slack's
     * request is held open (Cloud Run gives CPU only while a request is open, so work started after the response would
     * crawl); the intro is posted first so it never waits for it. A read-back longer than the hold-open time carries on
     * after the 200, as any held work does.
     */
    private void joined(JsonObject event, String team) {
        String channel = text(event, "channel");
        String user = text(event, "user");
        String bot;
        try {
            bot = slack.botUserId();
        } catch (RuntimeException e) {
            log.warn("member_joined_channel not handled: bot user unknown ({})", e.getMessage());
            return;
        }
        if (channel == null || user == null || !user.equals(bot)) {
            return;
        }
        touch(channel, team);
        if (ChannelSettings.OFF.equals(settings.mode(channel))) {
            log.info("Joined channel={} (Off: no intro)", channel);
        } else if (settings.markIntroduced(channel, team)) {
            post(channel, null, INTRO);
            log.info("Joined channel={}: intro posted", channel);
        }
        try {
            backfill.run(channel, team);
        } catch (RuntimeException e) {
            log.warn("Backfill failed: channel={} error={}", channel, e.toString());
        }
    }

    /**
     * The memory an answer gets: the channel's brief (a DM: the DM brief, keyed by the DM channel) and, in a channel,
     * the thread's stored messages without the one being answered (at most {@link #MEMORY_THREAD_LINES}; noise left
     * out). Anything that fails is left out: memory never stops an answer.
     */
    Zer0Agent.Memory memory(Question q) {
        String brief = null;
        List<String> lines = List.of();
        try {
            brief = (q.dm() ? briefs.dmBrief(q.channel()) : briefs.brief(q.channel()))
                    .map(ChannelBriefs.Brief::text).orElse(null);
        } catch (RuntimeException e) {
            log.warn("Brief not read: channel={} error={}", q.channel(), e.toString());
        }
        if (!q.dm() && !q.threadKey().isEmpty()) {
            try {
                lines = messages.recentThreadLines(q.channel(), q.threadKey(), q.ts(), MEMORY_THREAD_LINES);
            } catch (RuntimeException e) {
                log.warn("Thread memory not read: channel={} error={}", q.channel(), e.toString());
            }
        }
        return new Zer0Agent.Memory(brief, lines);
    }

    /**
     * The thread's messages before this one, oldest first, at most {@link #THREAD_LINES}. Slack lists the message
     * itself too once it is stored: everything from it on is left out.
     */
    private static List<SlackApi.Message> earlier(Incoming in, List<SlackApi.Message> all) {
        List<SlackApi.Message> out = new ArrayList<>();
        for (SlackApi.Message m : all) {
            if (in.ts().equals(m.ts())) {
                break;
            }
            out.add(m);
        }
        return out.size() > THREAD_LINES ? List.copyOf(out.subList(out.size() - THREAD_LINES, out.size())) : out;
    }

    /** One cheap model check (spec/agent.md). Over the budget or without a model it is not made: the default holds. */
    private AddressClassifier.Verdict judge(Incoming in, List<SlackApi.Message> thread, boolean mentioned) {
        boolean noBudget = !props.model().configured() || props.capped()
                && conversations.spentThisMonth().compareTo(props.monthlyBudgetUsd()) >= 0;
        if (noBudget) {
            return new AddressClassifier.Verdict(mentioned ? "eyes" : "silent", "not judged: no model or budget", 0, 0);
        }
        java.util.Map<String, String> names = new java.util.HashMap<>();
        List<String> lines = new ArrayList<>();
        for (SlackApi.Message m : thread) {
            String who = in.bot() != null && in.bot().equals(m.user()) ? "Zer0"
                    : m.user() == null ? "App" : name(m.user(), in.bot(), names);
            lines.add(who + ": " + readable(m.text(), in.bot(), names));
        }
        return classifier.judge(lines, name(in.user(), in.bot(), names), readable(in.raw(), in.bot(), names),
                mentioned);
    }

    /** Mentions as "@Name" (Zer0 as "@Zer0"), so the judgement sees who is talking to whom. */
    private String readable(String text, String bot, java.util.Map<String, String> names) {
        if (text == null) {
            return "";
        }
        java.util.regex.Matcher m = MENTION_ID.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String id = m.group(1);
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement("@" + name(id, bot, names)));
        }
        m.appendTail(out);
        return out.toString().strip();
    }

    private String name(String id, String bot, java.util.Map<String, String> names) {
        if (id.equals(bot)) {
            return "Zer0";
        }
        return names.computeIfAbsent(id, k -> {
            try {
                String n = slack.user(k).name();
                return n == null || n.isBlank() ? k : n;
            } catch (RuntimeException e) {
                return k;
            }
        });
    }

    /** The message without mentions, as the model is asked it. */
    private static String clean(String raw) {
        return MENTION.matcher(raw).replaceAll(" ").replaceAll("\\s+", " ").strip();
    }

    /** Logs a decision that ended without an answer, with the judgement's tokens and cost. */
    private void decided(Incoming in, String text, String outcome, long[] judged) {
        try {
            long conversation = conversations.conversation(in.channel(), in.threadKey(), false, null);
            conversations.insertDecision(conversation, in.user(), text, outcome, judged[0], judged[1],
                    props.model().cost(judged[0], judged[1]));
        } catch (RuntimeException e) {
            log.warn("Decision not logged: channel={} outcome={} error={}", in.channel(), outcome, e.getMessage());
        }
    }

    /** Slack's broadcast mentions: a post Zer0 makes for someone never pings the whole channel. */
    private static final java.util.regex.Pattern BROADCAST = java.util.regex.Pattern.compile(
            "<!(?:channel|here|everyone)(?:\\|[^>]*)?>");

    /**
     * A new message in the question's channel, made because the asker asked for it (SMA-247). It says who asked, and
     * broadcast mentions in it are dropped. Returns its permalink (null when Slack gives none); throws when Slack
     * refuses the post.
     */
    String postInChannel(Question q, String text) {
        String body = BROADCAST.matcher(text).replaceAll("").strip() + "\n_Posted by Zer0, asked by <@" + q.user()
                + ">._";
        String ts = slack.postMessage(q.channel(), null, body, null);
        log.info("Posted in channel: channel={} asker={} ts={}", q.channel(), q.user(), ts);
        return ts == null ? null : slack.permalink(q.channel(), ts);
    }

    /** Records that Zer0 heard from the channel (for the admin channels page). Failures are ignored. */
    private void touch(String channel, String team) {
        try {
            settings.touch(channel, team, slack.channelName(channel));
        } catch (RuntimeException e) {
            log.debug("Channel not recorded: {}", e.getMessage());
        }
    }

    /** Answers a question; {@code judged} holds the addressing judgement's tokens (input, output), added to the turn. */
    void answer(Question q, long[] judged) {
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
        if (!q.threadKey().isEmpty() && handledAsCorrection(q, asker, classifier, judged)) {
            return;
        }
        classifier[0] += judged[0];
        classifier[1] += judged[1];
        String statusTs;
        try {
            statusTs = slack.postMessage(q.channel(), q.replyThreadTs(), THINKING, null);
        } catch (RuntimeException e) {
            log.warn("Could not post in Slack, not answering: channel={} error={}", q.channel(), e.getMessage());
            return;
        }
        StatusLine status = new StatusLine(q.channel(), statusTs);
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
                access.identities(asker), AskerAccess.describe(asker), q.dm() ? null : text -> postInChannel(q, text));
        Zer0Agent.Reply reply;
        try {
            reply = agent.answer(q.text(), conversations.history(conversation, 10), memory(q), context, status);
        } finally {
            status.close(); // nothing held back may overwrite the answer
        }
        long turn = conversations.insert(conversation, q.user(), q.text(), reply);
        if (classifier[0] + classifier[1] > 0) {
            conversations.addCost(turn, classifier[0], classifier[1], props.model().cost(classifier[0], classifier[1]));
        }
        // The answer's proposals are one batch: one Confirm all / Cancel pair, valued with the turn id.
        List<ReplyRenderer.Pending> waiting = new ArrayList<>();
        if (reply.outcome() == Zer0Agent.Outcome.REPLIED) {
            int position = 0;
            for (Zer0Agent.Proposal p : reply.proposals()) {
                waiting.add(new ReplyRenderer.Pending(pending.insert(turn, q.user(), p, position++), p.summary()));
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
        if (!q.dm() && reply.done() != null) {
            for (Zer0Agent.Done d : reply.done()) {
                if (d.ok()) {
                    trackCreated(q.channel(), q.threadKey(), q.user(), d.url());
                    recordOrigin(d.server(), d.ref(), asker, q.teamId(), q.channel(), q.threadKey());
                }
            }
        }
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
    private boolean handledAsCorrection(Question q, AskerAccess.Asker asker, long[] spent, long[] judged) {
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
        long in = spent[0] + judged[0];
        long out = spent[1] + judged[1];
        conversations.insertCorrection(turn.conversationId(), q.user(), q.text(), ack, in, out,
                props.model().cost(in, out));
        post(q, ack);
        return true;
    }

    private boolean show(String channel, String ts, Zer0Agent.Reply reply, long turn,
            List<ReplyRenderer.Pending> waiting) {
        try {
            slack.updateMessage(channel, ts, fallback(reply.text()), ReplyRenderer.render(reply.text(), reply.sources(),
                    turn, reply.staleWarning(), waiting, reply.done() == null ? List.of() : reply.done()));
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
        post(q.channel(), q.replyThreadTs(), text);
    }

    private void post(String channel, String threadTs, String text) {
        try {
            slack.postMessage(channel, threadTs, text, null);
        } catch (RuntimeException e) {
            log.warn("Could not post in Slack: channel={} error={}", channel, e.getMessage());
        }
    }

    /**
     * The live progress line: at most one update a second (counted from the "Thinking…" post). A status held back by
     * that limit is shown when the second is up, unless a newer one replaced it or the answer came first. Failures are
     * ignored.
     */
    final class StatusLine implements Zer0Agent.Progress {
        private final String channel;
        private final String ts;
        private long last = System.nanoTime();
        private String held;
        private boolean flushScheduled;
        private boolean closed;

        StatusLine(String channel, String ts) {
            this.channel = channel;
            this.ts = ts;
        }

        @Override
        public synchronized void onStatus(String text) {
            if (closed || text == null) {
                return;
            }
            long wait = STATUS_INTERVAL_MS * 1_000_000 - (System.nanoTime() - last);
            if (wait <= 0 && !flushScheduled) {
                show(text);
                return;
            }
            held = text;
            if (!flushScheduled) {
                flushScheduled = true;
                long delayMs = Math.max(1, wait / 1_000_000 + 1);
                Thread.ofVirtual().start(() -> {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    flush();
                });
            }
        }

        private synchronized void flush() {
            flushScheduled = false;
            if (!closed && held != null) {
                String text = held;
                held = null;
                show(text);
            }
        }

        /** Called before the answer replaces the line; waits for an update in flight. */
        synchronized void close() {
            closed = true;
            held = null;
        }

        private void show(String text) {
            last = System.nanoTime();
            try {
                slack.updateMessage(channel, ts, ReplyRenderer.escape(text), null);
            } catch (RuntimeException e) {
                log.debug("Status update failed: {}", e.getMessage());
            }
        }
    }

    // ---- button clicks ----

    /** Handles a {@code block_actions} payload: feedback, a batch's Confirm all / Cancel, an old card's Confirm / Cancel. */
    public void interaction(JsonObject payload) {
        if (!"block_actions".equals(text(payload, "type")) || !(payload.get("actions") instanceof JsonArray actions)
                || actions.isEmpty() || !(actions.get(0) instanceof JsonObject action)) {
            return;
        }
        String actionId = text(action, "action_id");
        if (AgentNotifier.ACT_ACTION.equals(actionId)) {
            notifyAction(payload, action);
            return;
        }
        if (ReplyRenderer.CONFIRM_ALL.equals(actionId) || ReplyRenderer.CANCEL_ALL.equals(actionId)) {
            decideBatch(payload, action, ReplyRenderer.CONFIRM_ALL.equals(actionId));
            return;
        }
        if (ReplyRenderer.CONFIRM.equals(actionId) || ReplyRenderer.CANCEL.equals(actionId)) {
            decideOne(payload, action, ReplyRenderer.CONFIRM.equals(actionId));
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

    // ---- confirmation (spec/agent.md › "Actions (Phase 7)") ----

    static final String EXPIRED = "This request expired. Ask me again if you still want it done.";
    static final String HANDLED = "This was already handled.";

    /** A press on a card: who, where, and the card's message as Slack sent it (blocks may be null). */
    private record Press(String user, String team, String channel, String threadTs, String messageTs, JsonArray blocks,
            String text) {}

    /** The message to update: channel and ts, the blocks it had when pressed, its plain text. */
    private record Card(String channel, String ts, JsonArray blocks, String text, String threadTs) {}

    private static Press press(JsonObject payload) {
        String user = payload.get("user") instanceof JsonObject u ? text(u, "id") : null;
        String channel = payload.get("channel") instanceof JsonObject c ? text(c, "id") : null;
        JsonObject container = payload.get("container") instanceof JsonObject c ? c : null;
        String messageTs = text(container, "message_ts");
        String threadTs = text(container, "thread_ts") != null ? text(container, "thread_ts") : messageTs;
        JsonObject message = payload.get("message") instanceof JsonObject m ? m : null;
        JsonArray blocks = message != null && message.get("blocks") instanceof JsonArray b && !b.isEmpty() ? b : null;
        return new Press(user, team(payload), channel, threadTs, messageTs, blocks, text(message, "text"));
    }

    /** The card of a turn: where Zer0 posted the reply (from the log), with the blocks Slack sent or rebuilt ones. */
    private Card card(Press press, long turnId) {
        var stored = pending.card(turnId);
        String channel = stored.map(PendingCallLog.Card::channelId).orElse(press.channel());
        String ts = stored.map(PendingCallLog.Card::replyTs).orElse(null);
        if (ts == null) {
            ts = press.messageTs();
        }
        String reply = stored.map(PendingCallLog.Card::reply).orElse(null);
        JsonArray blocks = press.blocks() != null ? press.blocks()
                : ReplyRenderer.render(reply == null ? " " : reply, List.of(), turnId);
        String text = press.text() != null ? press.text() : reply == null ? "Zer0" : fallback(reply);
        return new Card(channel, ts, blocks, text, press.threadTs());
    }

    /** Shows {@code blocks} on the card. False when it could not (no ts, or Slack refused). */
    private boolean update(Card card, JsonArray blocks) {
        if (card.channel() == null || card.ts() == null) {
            return false;
        }
        try {
            slack.updateMessage(card.channel(), card.ts(), card.text(), blocks);
            return true;
        } catch (RuntimeException e) {
            log.warn("Card not updated: channel={} error={}", card.channel(), e.getMessage());
            return false;
        }
    }

    /**
     * May this person run (or cancel) a change on {@code server}? With roles: editor on it, and an identity to send.
     * Before the tenant has an owner: the legacy list for the agent.
     */
    private boolean mayChange(AskerAccess.Asker who, String server) {
        if (who.legacy()) {
            return agents.allowed(server, who.slackUserId());
        }
        return Roles.atLeast(who.roles().get(server), "editor") && access.identity(who, server) != null;
    }

    private static String denied(List<String> servers) {
        return "You need editor access to " + String.join(" and ", servers) + " for this. Ask a teammate who has it, "
                + "or a Zer0 admin.";
    }

    /**
     * The button of an agent's notification (value: the stored action's id; the payload is never trusted for what to
     * run). Only the notification's recipient may press it; the tool runs as that person, with their own roles
     * (the agent checks them too), once. On success the button is replaced by who used it; on refusal the reason is
     * shown to them alone and the button stays.
     */
    private void notifyAction(JsonObject payload, JsonObject action) {
        Press press = press(payload);
        long id;
        try {
            id = Long.parseLong(text(action, "value"));
        } catch (RuntimeException e) {
            return;
        }
        if (press.user() == null || press.channel() == null || notifyActions == null) {
            return;
        }
        var found = notifyActions.find(id);
        if (found.isEmpty() || "DONE".equals(found.get().status())) {
            ephemeral(press.channel(), press.threadTs(), press.user(), HANDLED);
            return;
        }
        NotifyActions.Row row = found.get();
        AskerAccess.Asker presser = access.resolve(press.team(), press.user());
        boolean recipient = row.tenant().equals(presser.tenant()) && (AgentNotifier.isSlackSub(row.recipientSub())
                ? row.recipientSub().equals("slack:" + presser.teamId() + ":" + presser.slackUserId())
                : presser.user() != null && row.recipientSub().equals(presser.user().id()));
        if (!recipient) {
            ephemeral(press.channel(), press.threadTs(), press.user(), "Only <@" + row.mentionUser()
                    + "> can use this button.");
            return;
        }
        if (!mayChange(presser, row.agent())) {
            ephemeral(press.channel(), press.threadTs(), press.user(), denied(List.of(row.agent())));
            return;
        }
        String identity = access.identity(presser, row.agent());
        if (!notifyActions.claim(id, press.user())) {
            ephemeral(press.channel(), press.threadTs(), press.user(), HANDLED);
            return;
        }
        McpResultView done;
        try {
            done = view(agents.callDirect(row.agent(), row.tool(), row.args().deepCopy(), identity));
        } catch (RuntimeException e) {
            log.warn("Notification action failed: id={} error={}", id, e.getMessage());
            notifyActions.reopen(id);
            ephemeral(press.channel(), press.threadTs(), press.user(),
                    "❌ " + ReplyRenderer.escape(row.agent() + " could not be reached right now."));
            return;
        }
        if (done.error() != null) {
            notifyActions.reopen(id);
            ephemeral(press.channel(), press.threadTs(), press.user(), "❌ " + ReplyRenderer.escape(done.error()));
            return;
        }
        notifyActions.done(id);
        log.info("Notification action run: id={} agent={} tool={} by={}", id, row.agent(), row.tool(), press.user());
        String line = AgentNotifier.doneLine(row.agent(), row.tool(), press.user());
        JsonArray blocks = press.blocks() == null ? null : ReplyRenderer.withoutNotifyButton(press.blocks(), line);
        Card card = new Card(press.channel(), press.messageTs(), blocks, press.text(), press.threadTs());
        if (blocks == null || !update(card, blocks)) {
            post(press.channel(), press.threadTs(), line);
        }
    }

    /**
     * "Confirm all (n)" / "Cancel" (value: the turn id). Any teammate with editor on every agent in the batch may
     * press; the batch is claimed in one statement, so a double click runs it once; the calls run in order as the
     * person who pressed, with the card showing progress and then one ✅/❌ line per call.
     */
    private void decideBatch(JsonObject payload, JsonObject action, boolean confirm) {
        Press press = press(payload);
        long turnId;
        try {
            turnId = Long.parseLong(text(action, "value"));
        } catch (RuntimeException e) {
            return;
        }
        if (press.user() == null) {
            return;
        }
        List<PendingCallLog.Pending> batch = pending.batch(turnId);
        if (batch.isEmpty()) {
            ephemeral(press.channel(), press.threadTs(), press.user(), HANDLED);
            return;
        }
        List<PendingCallLog.Pending> open = batch.stream().filter(p -> "PENDING".equals(p.status())).toList();
        if (open.isEmpty()) {
            boolean expired = batch.stream().allMatch(p -> "EXPIRED".equals(p.status()));
            ephemeral(press.channel(), press.threadTs(), press.user(), expired ? EXPIRED : HANDLED);
            return;
        }
        // Roles are checked now, for the person pressing: access may have changed, and anyone may press.
        AskerAccess.Asker presser = access.resolve(press.team(), press.user());
        List<String> missing = open.stream().map(PendingCallLog.Pending::server).distinct()
                .filter(server -> !mayChange(presser, server)).toList();
        if (!missing.isEmpty()) {
            log.info("Batch not decided: turn={} user={} lacks editor on {}", turnId, press.user(), missing);
            ephemeral(press.channel(), press.threadTs(), press.user(), denied(missing));
            return;
        }
        List<PendingCallLog.Pending> claimed = pending.claimBatch(turnId, press.user(), confirm ? "RUNNING" : "CANCELLED");
        Card card = card(press, turnId);
        if (claimed.isEmpty()) {
            // Not claimable: it expired, or another press took it (a double click).
            if (pending.expireBatch(turnId) > 0) {
                update(card, ReplyRenderer.batchState(card.blocks(), "⌛ Expired: nothing was done."));
                ephemeral(press.channel(), press.threadTs(), press.user(), EXPIRED);
            } else {
                ephemeral(press.channel(), press.threadTs(), press.user(), HANDLED);
            }
            return;
        }
        String who = "<@" + press.user() + ">";
        if (!confirm) {
            log.info("Batch cancelled: turn={} calls={} by={}", turnId, claimed.size(), press.user());
            if (!update(card, ReplyRenderer.batchState(card.blocks(), "Cancelled by " + who + ": nothing was done."))) {
                ephemeral(press.channel(), press.threadTs(), press.user(), "Cancelled.");
            }
            return;
        }
        run(claimed, presser, card, ReplyRenderer::batchState);
    }

    /**
     * A Confirm / Cancel button of a card from before Phase 7 (value: one pending_call id). Treated as a batch of
     * one: any teammate with editor may press. The asker who lost editor still gets the old answer (the call fails);
     * anyone else without it is told so and the call stays open.
     */
    private void decideOne(JsonObject payload, JsonObject action, boolean confirm) {
        Press press = press(payload);
        long id;
        try {
            id = Long.parseLong(text(action, "value"));
        } catch (RuntimeException e) {
            return;
        }
        if (press.user() == null || press.channel() == null) {
            return;
        }
        var found = pending.find(id);
        if (found.isEmpty()) {
            return;
        }
        var call = found.get();
        AskerAccess.Asker presser = access.resolve(press.team(), press.user());
        boolean may = mayChange(presser, call.server());
        if (!may && !call.requestedBy().equals(press.user())) {
            ephemeral(press.channel(), press.threadTs(), press.user(), denied(List.of(call.server())));
            return;
        }
        if (!pending.claim(id, press.user(), confirm ? "RUNNING" : "CANCELLED")) {
            boolean expired = pending.expire(id)
                    || "EXPIRED".equals(pending.find(id).map(PendingCallLog.Pending::status).orElse(""));
            ephemeral(press.channel(), press.threadTs(), press.user(), expired ? EXPIRED : HANDLED);
            return;
        }
        Card card = card(press, call.turnId());
        java.util.function.BiFunction<JsonArray, String, JsonArray> place = (b, s) -> ReplyRenderer.pendingState(b, id, s);
        String who = "<@" + press.user() + ">";
        if (!confirm) {
            if (!update(card, place.apply(card.blocks(), "Cancelled by " + who + ": nothing was done."))) {
                ephemeral(press.channel(), press.threadTs(), press.user(), "Cancelled.");
            }
            return;
        }
        if (!may) {
            String reason = denied(List.of(call.server()));
            pending.finish(id, false, null, reason);
            ephemeral(press.channel(), press.threadTs(), press.user(), "❌ Couldn't do it: " + ReplyRenderer.escape(reason));
            update(card, place.apply(card.blocks(), "❌ " + summary(call) + ": " + ReplyRenderer.escape(reason)));
            return;
        }
        run(List.of(call), presser, card, place);
    }

    /**
     * Runs claimed calls in order as {@code presser}: the card shows "Copying 2/3…" before each, then one ✅/❌ line
     * per call and who confirmed. When the card cannot be updated, the lines are posted in the thread instead.
     */
    private void run(List<PendingCallLog.Pending> calls, AskerAccess.Asker presser, Card card,
            java.util.function.BiFunction<JsonArray, String, JsonArray> place) {
        String who = "<@" + presser.slackUserId() + ">";
        List<String> lines = new ArrayList<>();
        int n = calls.size();
        boolean cardWorks = true;
        for (int i = 0; i < n; i++) {
            PendingCallLog.Pending call = calls.get(i);
            if (cardWorks) {
                String progress = verb(call.tool()) + (n > 1 ? " " + (i + 1) + "/" + n : "") + "…";
                cardWorks = update(card, place.apply(card.blocks(), progress + " Confirmed by " + who + "."));
            }
            lines.add(runOne(call, presser, card));
        }
        String result = String.join("\n", lines) + "\nConfirmed by " + who + ".";
        log.info("Batch run: turn={} calls={} by={} failed={}", calls.get(0).turnId(), n, presser.slackUserId(),
                lines.stream().filter(l -> l.startsWith("❌")).count());
        if (!update(card, place.apply(card.blocks(), result))) {
            post(card.channel(), card.threadTs(), result);
        }
    }

    /** One claimed call, as the person who pressed. Records the outcome; returns its ✅/❌ line. */
    private String runOne(PendingCallLog.Pending call, AskerAccess.Asker presser, Card card) {
        String identity = access.identity(presser, call.server());
        if (identity == null && presser.enforced()) {
            // Roles decide here: nothing is sent to an agent without saying who is asking.
            String reason = denied(List.of(call.server()));
            pending.finish(call.id(), false, null, reason);
            return "❌ " + summary(call) + ": " + ReplyRenderer.escape(reason);
        }
        JsonObject args = call.arguments().deepCopy();
        if (args.has("asker_slack_id")) {
            args.addProperty("asker_slack_id", presser.slackUserId()); // it runs as the person who confirmed
        }
        try {
            McpResultView done = view(agents.callDirect(call.server(), call.tool(), args, identity));
            if (done.error() == null) {
                pending.finish(call.id(), true, done.url(), null);
                trackCreated(card.channel(), card.threadTs(), call.requestedBy(), done.url());
                String ref = AgentOrigins.startedRef(call.server(), call.tool(), done.structured());
                // A top-level DM is Zer0's conversation with the empty thread key; a card there has no thread.
                String key = ChannelMessages.isDm(card.channel()) && card.threadTs() != null
                        && card.threadTs().equals(card.ts()) ? "" : card.threadTs();
                recordOrigin(call.server(), ref, presser, presser.teamId(), card.channel(), key);
                return "✅ " + (done.link() != null ? done.link() : summary(call));
            }
            pending.finish(call.id(), false, null, done.error());
            return "❌ " + summary(call) + ": " + ReplyRenderer.escape(done.error());
        } catch (RuntimeException e) {
            log.warn("Confirmed call failed: pending={} error={}", call.id(), e.getMessage());
            String reason = call.server() + " could not be reached right now.";
            pending.finish(call.id(), false, null, reason);
            return "❌ " + summary(call) + ": " + ReplyRenderer.escape(reason);
        }
    }

    /** The proposal's summary (already escaped mrkdwn) on one line. */
    private static String summary(PendingCallLog.Pending call) {
        String s = call.summary() == null ? call.tool() : call.summary().replaceAll("\\s*\\n\\s*", " ").strip();
        return s.length() <= 300 ? s : s.substring(0, 299) + "…";
    }

    /** The progress verb for a tool: drive_copy_file → Copying, *_create_* → Creating, … else Working. */
    static String verb(String tool) {
        String t = tool == null ? "" : tool.toLowerCase(java.util.Locale.ROOT);
        if (t.contains("copy")) {
            return "Copying";
        }
        if (t.contains("move")) {
            return "Moving";
        }
        if (t.contains("delete") || t.contains("remove")) {
            return "Deleting";
        }
        if (t.contains("create") || t.contains("add")) {
            return "Creating";
        }
        if (t.contains("comment")) {
            return "Commenting";
        }
        if (t.contains("update") || t.contains("set")) {
            return "Updating";
        }
        if (t.contains("collect")) {
            return "Collecting";
        }
        return "Working";
    }

    private record McpResultView(String error, String url, String link, JsonObject structured) {}

    private static McpResultView view(com.zer0.mcp.McpClient.Result result) {
        if (result.isError()) {
            String err = text(result.structured(), "error") != null ? text(result.structured(), "error")
                    : text(result.structured(), "message") != null ? text(result.structured(), "message")
                    : result.text() == null || result.text().isBlank() ? "the tool reported an error" : result.text();
            return new McpResultView(err.length() > 300 ? err.substring(0, 299) + "…" : err, null, null, null);
        }
        JsonObject s = result.structured();
        String url = text(s, "url");
        String label = text(s, "identifier") != null ? text(s, "identifier") : text(s, "title");
        boolean web = url != null && url.startsWith("http");
        // No label and no link: null, and the caller shows the proposal's summary instead.
        String link = label == null && !web ? null : ReplyRenderer.link(url, label == null ? "the result" : label);
        return new McpResultView(null, url, link, s);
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
