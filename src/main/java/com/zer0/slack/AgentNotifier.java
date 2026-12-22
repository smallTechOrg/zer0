package com.zer0.slack;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.zer0.identity.Directory;
import com.zer0.identity.Roles;
import com.zer0.memory.ChannelMessages;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Delivers an agent's notification to one person as a Slack DM (POST /api/agents/notify, spec/identity.md): checks
 * that the recipient is a member of the tenant with at least {@code viewer} on the agent, finds their linked Slack
 * account(s) in the tenant's workspace, renders the message so that nothing the agent wrote is read as Slack markup,
 * and drops a {@code dedupe_key} the agent already sent in the last 24 hours (answered as the first time).
 *
 * <p>Logs agent, tenant, sub, kind and the decision only: never the title, the text or the links.
 */
@Component
public class AgentNotifier {

    private static final Logger log = LoggerFactory.getLogger(AgentNotifier.class);
    /** {@code slack:<team id>:<Slack user id>}, the pseudo subject of an unlinked Slack user. */
    static final Pattern SLACK_SUB = Pattern.compile("slack:([A-Z0-9]{1,32}):([A-Z0-9]{1,32})");
    static final String OPEN_ACTION = "zer0_notify_open";
    static final String DEMO_ACTION = "zer0_notify_demo";
    private static final DateTimeFormatter FALLBACK_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    /** What an agent asked to send; every field already validated (AgentNotifyController). */
    public record Notification(String agent, String tenant, String recipientSub, String kind, String title,
            String text, String url, String demoUrl, Instant deadlineAt, String dedupeKey, String ref,
            Action action) {

        public Notification(String agent, String tenant, String recipientSub, String kind, String title, String text,
                String url, String demoUrl, Instant deadlineAt, String dedupeKey) {
            this(agent, tenant, recipientSub, kind, title, text, url, demoUrl, deadlineAt, dedupeKey, null, null);
        }
    }

    /** The one button an agent may add: one of its own allowlisted tools with small arguments (validated). */
    public record Action(String tool, String label, JsonObject args) {}

    /**
     * The tools a notification may offer as a button, "agent:tool", with the line shown once someone used it
     * ({@code %s} is the Slack mention of who did). Zer0 decides this, not the agent.
     */
    private static final java.util.Map<String, String> ACTIONABLE = java.util.Map.of(
            "code0:approve_repo_change", "Approved by %s — code0 is making the change");
    public static final String ACT_ACTION = "zer0_notify_act";

    public static boolean actionable(String agent, String tool) {
        return ACTIONABLE.containsKey(agent + ":" + tool);
    }

    /** What to show in place of the button once {@code user} ran it. */
    public static String doneLine(String agent, String tool, String user) {
        return ACTIONABLE.getOrDefault(agent + ":" + tool, "Done by %s").formatted("<@" + user + ">");
    }

    /** The answer: delivered (or a repeat of a delivered one), not delivered with a reason, or Slack failed. */
    public enum Outcome {
        DELIVERED("delivered"), NO_SLACK_LINK("no_slack_link"), NO_ACCESS("no_access"),
        UNKNOWN_RECIPIENT("unknown_recipient"), SLACK_FAILED("slack_failed");

        private final String code;

        Outcome(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }

        static Outcome of(String code) {
            for (Outcome o : values()) {
                if (o.code.equals(code)) {
                    return o;
                }
            }
            return DELIVERED;
        }
    }

    private final JdbcClient jdbc;
    private final Directory directory;
    private final AskerAccess access;
    private final SlackApi slack;
    private final com.zer0.log.ConversationLog conversations;
    private final AgentOrigins origins;
    private final NotifyActions actions;

    public AgentNotifier(JdbcClient jdbc, Directory directory, AskerAccess access, SlackApi slack,
            com.zer0.log.ConversationLog conversations, AgentOrigins origins, NotifyActions actions) {
        this.actions = actions;
        this.origins = origins;
        this.conversations = conversations;
        this.jdbc = jdbc;
        this.directory = directory;
        this.access = access;
        this.slack = slack;
    }

    public static boolean isSlackSub(String sub) {
        return sub != null && SLACK_SUB.matcher(sub).matches();
    }

    public Outcome notify(Notification n) {
        Optional<Outcome> earlier = claim(n);
        if (earlier.isPresent()) {
            log.info("Notify: agent={} tenant={} sub={} kind={} decision=duplicate ({})", n.agent(), n.tenant(),
                    n.recipientSub(), n.kind(), earlier.get().code());
            return earlier.get();
        }
        Outcome outcome;
        try {
            outcome = deliver(n);
        } catch (RuntimeException e) {
            release(n);
            throw e;
        }
        if (outcome == Outcome.SLACK_FAILED) {
            // Nothing was sent: forget the key, so the agent's retry is sent rather than answered as a repeat.
            release(n);
        } else {
            jdbc.sql("UPDATE agent_notification SET outcome = ? WHERE agent = ? AND dedupe_key = ?")
                    .param(outcome.code()).param(n.agent()).param(n.dedupeKey()).update();
        }
        log.info("Notify: agent={} tenant={} sub={} kind={} decision={}", n.agent(), n.tenant(), n.recipientSub(),
                n.kind(), outcome.code());
        return outcome;
    }

    /**
     * Records the key, or, when the agent sent it in the last 24 hours, returns the first answer (delivered while the
     * first request is still sending). One statement, so two concurrent requests with the same key send once.
     */
    private Optional<Outcome> claim(Notification n) {
        jdbc.sql("DELETE FROM agent_notification WHERE created_at < now() - interval '2 days'").update();
        jdbc.sql("DELETE FROM agent_origin WHERE created_at < now() - interval '30 days'").update();
        actions.prune();
        int claimed = jdbc.sql("""
                INSERT INTO agent_notification (agent, dedupe_key, tenant, recipient_sub, kind) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (agent, dedupe_key) DO UPDATE SET tenant = EXCLUDED.tenant,
                    recipient_sub = EXCLUDED.recipient_sub, kind = EXCLUDED.kind, outcome = NULL, created_at = now()
                WHERE agent_notification.created_at < now() - interval '24 hours'""")
                .param(n.agent()).param(n.dedupeKey()).param(n.tenant()).param(n.recipientSub()).param(n.kind())
                .update();
        if (claimed == 1) {
            return Optional.empty();
        }
        String outcome = jdbc.sql("SELECT outcome FROM agent_notification WHERE agent = ? AND dedupe_key = ?")
                .param(n.agent()).param(n.dedupeKey()).query(String.class).optional().orElse(null);
        return Optional.of(outcome == null ? Outcome.DELIVERED : Outcome.of(outcome));
    }

    private void release(Notification n) {
        jdbc.sql("DELETE FROM agent_notification WHERE agent = ? AND dedupe_key = ? AND outcome IS NULL")
                .param(n.agent()).param(n.dedupeKey()).update();
    }

    private Outcome deliver(Notification n) {
        List<String> slackUsers = new ArrayList<>();
        Set<String> recipients = new HashSet<>(); // "team:user" of every Slack account the notification is for
        Matcher slackSub = SLACK_SUB.matcher(n.recipientSub());
        if (slackSub.matches()) {
            String team = slackSub.group(1);
            String user = slackSub.group(2);
            if (!directory.workspaceTenant(team).map(n.tenant()::equals).orElse(false)) {
                return Outcome.UNKNOWN_RECIPIENT;
            }
            // The same checks as a question from that Slack user: profile in this workspace, not a guest, bot or
            // deleted; the linked account's roles, or the tenant's default roles for an unlinked domain member.
            AskerAccess.Asker asker = access.resolve(team, user);
            if (!asker.verified() || !n.tenant().equals(asker.tenant())) {
                return Outcome.UNKNOWN_RECIPIENT;
            }
            if (!Roles.atLeast(asker.roles().get(n.agent()), "viewer")) {
                return Outcome.NO_ACCESS;
            }
            slackUsers.add(user);
            recipients.add(team + ":" + user);
        } else {
            Optional<Directory.AppUser> person = directory.user(n.recipientSub());
            if (person.isEmpty() || directory.tenantRole(n.tenant(), person.get().id()).isEmpty()) {
                return Outcome.UNKNOWN_RECIPIENT;
            }
            if (!Roles.atLeast(directory.agentRoles(n.tenant(), person.get().id()).get(n.agent()), "viewer")) {
                return Outcome.NO_ACCESS;
            }
            directory.slackLinksIn(n.tenant(), person.get().id()).forEach(l -> {
                slackUsers.add(l.slackUserId());
                recipients.add(l.teamId() + ":" + l.slackUserId());
            });
            if (slackUsers.isEmpty()) {
                return Outcome.NO_SLACK_LINK;
            }
        }
        if (deliverInThread(n, recipients)) {
            return Outcome.DELIVERED;
        }
        String fallback = fallback(n);
        int sent = 0;
        for (String user : slackUsers) {
            Long action = null;
            try {
                String dm = slack.openDm(user);
                action = newAction(n, user);
                String ts = slack.postMessage(dm, null, fallback, blocks(n, action));
                sent++;
                remember(n, dm, ts);
            } catch (SlackApi.SlackException e) {
                dropAction(action);
                log.warn("Notify: agent={} tenant={} sub={} Slack DM failed: {}", n.agent(), n.tenant(),
                        n.recipientSub(), e.code());
            }
        }
        return sent > 0 ? Outcome.DELIVERED : Outcome.SLACK_FAILED;
    }

    /**
     * Posts the notification in the Slack thread where the person asked Zer0 to start this work, when Zer0 itself
     * recorded that origin ({@link AgentOrigins}) for the agent's {@code ref} in this tenant and the person who asked
     * is the recipient. Anything else, or any failure, returns false and the caller sends the DM as usual: an agent
     * never chooses the channel.
     */
    private boolean deliverInThread(Notification n, Set<String> recipients) {
        if (n.ref() == null || !AgentOrigins.validRef(n.ref())) {
            return false;
        }
        try {
            Optional<AgentOrigins.Origin> origin = origins.find(n.agent(), n.ref(), n.tenant());
            if (origin.isEmpty() || !n.tenant().equals(origin.get().tenant())
                    || !recipients.contains(origin.get().slackTeam() + ":" + origin.get().slackUserId())) {
                return false;
            }
            AgentOrigins.Origin o = origin.get();
            String thread = o.threadTs().isEmpty() ? null : o.threadTs();
            String mention = "<@" + o.slackUserId() + ">";
            Long action = newAction(n, o.slackUserId());
            try {
                JsonArray withMention = new JsonArray();
                withMention.add(mentionBlock(mention));
                blocks(n, action).forEach(withMention::add);
                String ts = slack.postMessage(o.channelId(), thread, mention + " " + fallback(n), withMention);
                rememberIn(n, o.channelId(), o.threadTs(), ts);
                return true;
            } catch (RuntimeException e) {
                dropAction(action);
                throw e;
            }
        } catch (RuntimeException e) {
            log.warn("Notify: agent={} tenant={} sub={} not posted in the thread, sending a DM: {}", n.agent(),
                    n.tenant(), n.recipientSub(), e instanceof SlackApi.SlackException s ? s.code() : e.toString());
            return false;
        }
    }

    /** Stores the notification's action for a message to {@code mentionUser}; null without one (or if it cannot be kept). */
    private Long newAction(Notification n, String mentionUser) {
        if (n.action() == null) {
            return null;
        }
        try {
            return actions.create(n.agent(), n.tenant(), n.recipientSub(), mentionUser, n.action().tool(),
                    n.action().args());
        } catch (RuntimeException e) {
            log.warn("Notify: agent={} tenant={} action not kept, sending without the button: {}", n.agent(),
                    n.tenant(), e.toString());
            return null;
        }
    }

    private void dropAction(Long id) {
        if (id != null) {
            try {
                actions.delete(id);
            } catch (RuntimeException e) {
                log.debug("Action not removed: {}", e.toString());
            }
        }
    }

    /** A context line Zer0 writes itself that pings the person (the agent's text never reaches this mrkdwn). */
    private static JsonObject mentionBlock(String mention) {
        JsonObject block = new JsonObject();
        block.addProperty("type", "context");
        JsonArray elements = new JsonArray();
        JsonObject mrkdwn = new JsonObject();
        mrkdwn.addProperty("type", "mrkdwn");
        mrkdwn.addProperty("text", mention);
        elements.add(mrkdwn);
        block.add("elements", elements);
        return block;
    }

    /**
     * Keeps the delivered notification as a turn of the person's DM conversation, so that "approve it" in that DM
     * reaches the agent with what Zer0 told them. Never fails the delivery: a failure is logged and ignored.
     */
    private void remember(Notification n, String dmChannel, String ts) {
        rememberIn(n, dmChannel, "", ts);
    }

    /** As {@link #remember} for any conversation: the DM (empty thread key) or the thread the work was asked in. */
    private void rememberIn(Notification n, String channel, String threadKey, String ts) {
        try {
            long conversation = conversations.conversation(channel, threadKey, ChannelMessages.isDm(channel), null);
            conversations.insertNotification(conversation, "(Zer0 sent you this notification on behalf of "
                    + oneLine(n.agent()) + "; no question was asked)", memo(n), ts);
        } catch (RuntimeException e) {
            log.warn("Notify: agent={} tenant={} sub={} not kept in the conversation: {}", n.agent(), n.tenant(),
                    n.recipientSub(), e.toString());
        }
    }

    /** What Zer0 told the person, as plain text for the agent's context: kind, title, text and links; at most 1200 chars. */
    public static String memo(Notification n) {
        StringBuilder b = new StringBuilder(label(n.kind())).append(": ").append(oneLine(n.title()));
        b.append('\n').append(clean(n.text(), true).strip());
        if (n.action() != null) {
            // So that "approve it" in the thread reaches the agent with the ids its tool needs.
            b.append("\nZer0 showed an \"").append(oneLine(n.action().label())).append("\" button: ")
                    .append(oneLine(n.agent())).append("__").append(oneLine(n.action().tool())).append(' ')
                    .append(n.action().args());
        }
        b.append("\nLink: ").append(oneLine(n.url()));
        if (n.demoUrl() != null) {
            b.append("\nDemo: ").append(oneLine(n.demoUrl()));
        }
        if (n.deadlineAt() != null) {
            b.append("\nAnswer by: ").append(FALLBACK_TIME.format(n.deadlineAt()));
        }
        b.append("\n(From ").append(oneLine(n.agent())).append(" via Zer0.)");
        return b.length() <= 1200 ? b.toString() : b.substring(0, 1199) + "…";
    }

    // ---- rendering ----

    /**
     * The message: the title as a header and the text as a section, both {@code plain_text} (Slack never reads
     * mentions, links or formatting in plain text), a context line Zer0 writes itself (who sent it, the deadline in
     * the reader's own time zone), and link buttons. The agent's text never reaches a mrkdwn field unescaped.
     */
    static JsonArray blocks(Notification n) {
        return blocks(n, null);
    }

    /** As above, with the primary button of the stored action {@code actionId} first (null: none). */
    static JsonArray blocks(Notification n, Long actionId) {
        JsonArray blocks = new JsonArray();
        JsonObject header = new JsonObject();
        header.addProperty("type", "header");
        header.add("text", plain(oneLine(n.title())));
        blocks.add(header);
        JsonObject section = new JsonObject();
        section.addProperty("type", "section");
        section.add("text", plain(clean(n.text(), true)));
        blocks.add(section);
        StringBuilder context = new StringBuilder(label(n.kind())).append(" · from ").append(n.agent());
        if (n.deadlineAt() != null) {
            context.append(" · answer by ").append(slackDate(n.deadlineAt()));
        }
        JsonObject contextBlock = new JsonObject();
        contextBlock.addProperty("type", "context");
        JsonArray elements = new JsonArray();
        JsonObject mrkdwn = new JsonObject();
        mrkdwn.addProperty("type", "mrkdwn");
        mrkdwn.addProperty("text", context.toString());
        elements.add(mrkdwn);
        contextBlock.add("elements", elements);
        blocks.add(contextBlock);
        JsonObject actions = new JsonObject();
        actions.addProperty("type", "actions");
        JsonArray buttons = new JsonArray();
        JsonObject open = button("needs_you".equals(n.kind()) ? "Answer in " + n.agent() : "Open in " + n.agent(),
                OPEN_ACTION, n.url());
        if (actionId != null) {
            JsonObject act = new JsonObject();
            act.addProperty("type", "button");
            act.add("text", plain(oneLine(n.action().label())));
            act.addProperty("action_id", ACT_ACTION);
            act.addProperty("value", String.valueOf(actionId));
            act.addProperty("style", "primary");
            buttons.add(act);
        } else {
            open.addProperty("style", "primary");
        }
        buttons.add(open);
        if (n.demoUrl() != null) {
            buttons.add(button("Open demo", DEMO_ACTION, n.demoUrl()));
        }
        actions.add("elements", buttons);
        blocks.add(actions);
        return blocks;
    }

    /** The notification text (push notifications, clients without blocks): Slack's control characters escaped. */
    static String fallback(Notification n) {
        return label(n.kind()) + ": " + ReplyRenderer.escape(oneLine(n.title()));
    }

    /** Slack's date token: shown in the reader's own time zone, with a UTC fallback for clients that cannot. */
    static String slackDate(Instant at) {
        return "<!date^" + at.getEpochSecond() + "^{date_short_pretty} at {time}|" + FALLBACK_TIME.format(at) + ">";
    }

    private static String label(String kind) {
        return switch (kind) {
            case "needs_you" -> "✋ Needs you";
            case "succeeded" -> "✅ Done";
            default -> "❌ Failed";
        };
    }

    private static String oneLine(String s) {
        return clean(s, false).replaceAll("\\s+", " ").strip();
    }

    /**
     * Control characters and bidirectional overrides (which could make text read differently from what it is)
     * become spaces; newlines stay in the text when {@code keepNewlines}.
     */
    static String clean(String s, boolean keepNewlines) {
        StringBuilder out = new StringBuilder(s.length());
        s.codePoints().forEach(c -> {
            boolean newline = c == '\n';
            boolean control = Character.getType(c) == Character.CONTROL || (c >= 0x202A && c <= 0x202E)
                    || (c >= 0x2066 && c <= 0x2069) || c == 0x200E || c == 0x200F || c == 0x061C;
            if (newline && keepNewlines) {
                out.append('\n');
            } else if (control) {
                out.append(' ');
            } else {
                out.appendCodePoint(c);
            }
        });
        String result = out.toString().strip();
        return result.isEmpty() ? " " : result;
    }

    private static JsonObject plain(String text) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "plain_text");
        o.addProperty("text", text);
        o.addProperty("emoji", true);
        return o;
    }

    private static JsonObject button(String label, String actionId, String url) {
        JsonObject button = new JsonObject();
        button.addProperty("type", "button");
        button.add("text", plain(label));
        button.addProperty("action_id", actionId);
        button.addProperty("url", url);
        return button;
    }
}
