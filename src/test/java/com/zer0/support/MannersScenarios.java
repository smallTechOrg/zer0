package com.zer0.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.zer0.slack.ChannelSettings;
import com.zer0.slack.SlackApi;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The channel-manners scenarios S1–S13 of spec/roadmap.md › Phase 6, as data, plus what both {@code
 * ChannelMannersTest} (scripted model) and {@code LiveChannelMannersCheck} (real model) need to play them: seeding the
 * thread (a {@code conversation} with Zer0's {@code REPLIED} turn, and the messages in {@link FakeSlackServer}), the
 * signed event bodies, and reading what Zer0 did from the fake Slack's calls.
 */
public final class MannersScenarios {

    public static final String SAI = "USAI";
    public static final String VARTIKA = "UVAR";
    public static final String BOT = FakeSlackServer.BOT;
    public static final String BOT_ID = FakeSlackServer.BOT_ID;
    public static final String TEAM = "T1";
    public static final Map<String, String> NAMES = Map.of(SAI, "Sai", VARTIKA, "Vartika", BOT, "Zer0");

    /** What Zer0 should do with the event. */
    public enum Expect {
        /** a reply in the thread (or the DM): a status line, then the answer */
        REPLY,
        /** nothing at all: no message, no reaction, no private note */
        SILENT,
        /** 👀 on the message, nothing else */
        EYES,
        /** one one-line acknowledgement of a quiet / unquiet command in the thread */
        ACK,
        /** one top-level intro line */
        INTRO,
        /** no post, exactly one private note "An admin has switched me off in this channel." */
        OFF_NOTE
    }

    /** One message already in the thread. {@code user} is a Slack user id; BOT means Zer0's own message. */
    public record Line(String user, String text) {}

    /**
     * One event under test. {@code type}: app_mention, message or member_joined_channel. {@code outcome}: the turn
     * outcome logged for it, or null when no turn is expected. {@code judged}: the model judgement
     * ({@code classify_message}) must run exactly once for it (else never); {@code verdict} is what the scripted judge
     * answers. {@code maxLines} / {@code maxChars}: limits of the reply (0 = none).
     */
    public record Step(String user, String text, String type, Expect expect, String outcome, boolean judged,
            String verdict, int maxLines, int maxChars) {

        public boolean mention() {
            return "app_mention".equals(type);
        }
    }

    /**
     * One scenario. {@code thread}: the messages before the event (empty: the event is a top-level message, or the
     * DM). {@code off}: the channel was set Off on the admin page. {@code live}: also played by the live check.
     */
    public record Scenario(String id, String title, int index, boolean dm, boolean off, List<Line> thread,
            List<Step> steps, boolean live) {

        public String channel() {
            return (dm ? "D" : "C") + "MANNERS" + id;
        }

        /** The thread the event is in, or null for a top-level message / the DM. */
        public String threadTs() {
            return thread.isEmpty() ? null : lineTs(0);
        }

        public String lineTs(int line) {
            return base() + "." + String.format("%06d", line + 1);
        }

        public String stepTs(int step) {
            return base() + "." + String.format("%06d", 100 + step);
        }

        private long base() {
            return 1_765_000_000L + index * 1000L;
        }

        @Override
        public String toString() {
            return id + " " + title;
        }
    }

    private MannersScenarios() {}

    // ---- the cases ----

    private static final List<Line> REFUND_ANSWERED = List.of(
            new Line(SAI, "<@" + BOT + "> what's the refund window for monthly customers?"),
            new Line(BOT, "Monthly customers have 21 days."));
    private static final List<Line> S1_THREAD = plus(REFUND_ANSWERED,
            new Line(SAI, "Vartika, I've updated the client proposal with that."));
    private static final List<Line> S2_THREAD = List.of(
            new Line(VARTIKA, "<@" + BOT + "> find the latest homepage design doc"),
            new Line(BOT, "Here it is: Homepage v3."),
            new Line(SAI, "Also look at the pricing page mock, Vartika"));

    public static List<Scenario> all() {
        return List.of(
                new Scenario("S1", "thanks to someone else in Zer0's thread", 1, false, false, S1_THREAD,
                        List.of(message(VARTIKA, "Thanks Sai", Expect.SILENT, "SILENT", true, "silent")), true),
                new Scenario("S2", "an opinion in Zer0's thread", 2, false, false, S2_THREAD,
                        List.of(message(VARTIKA, "This too. Not bad I would say", Expect.SILENT, "SILENT", true,
                                "silent")), true),
                new Scenario("S3", "FYI to someone else", 3, false, false, S1_THREAD,
                        List.of(message(SAI, "FYI <@" + VARTIKA + ">", Expect.SILENT, "SILENT", false, null)), false),
                new Scenario("S4", "FYI to Zer0", 4, false, false, S1_THREAD,
                        List.of(mention(SAI, "FYI <@" + BOT + ">", Expect.EYES, "EYES", false, null)), false),
                new Scenario("S5", "Zer0 tagged in passing", 5, false, false, S1_THREAD,
                        List.of(mention(VARTIKA, "<@" + VARTIKA + "> the numbers are in the sheet <@" + BOT + ">",
                                Expect.EYES, "EYES", true, "eyes")), true),
                new Scenario("S6", "a question to Zer0", 6, false, false, List.of(),
                        List.of(reply(mention(SAI, "<@" + BOT + "> how long do monthly customers have for a refund?",
                                Expect.REPLY, "REPLIED", false, null), 3, 400)), true),
                new Scenario("S7", "a follow-up question from the person Zer0 answered", 7, false, false,
                        REFUND_ANSWERED,
                        List.of(message(SAI, "and for annual plans?", Expect.REPLY, "REPLIED", false, null)), true),
                new Scenario("S8", "a judged follow-up from the person Zer0 answered", 8, false, false,
                        REFUND_ANSWERED,
                        List.of(message(SAI, "what about annual plans then", Expect.REPLY, "REPLIED", true, "reply")),
                        true),
                new Scenario("S9", "quiet in the thread", 9, false, false, REFUND_ANSWERED, List.of(
                        message(SAI, "Zer0, quiet here", Expect.ACK, "QUIET", false, null),
                        // scripted "reply" would be wrong here: the judge must not even be asked
                        message(SAI, "what about annual plans then", Expect.SILENT, "SILENT", false, "reply"),
                        mention(SAI, "<@" + BOT + "> what about annual plans?", Expect.REPLY, "REPLIED", false, null)),
                        true),
                new Scenario("S10", "status question in a DM", 10, true, false, List.of(),
                        List.of(reply(new Step(SAI, "are you working?", "message", Expect.REPLY, "REPLIED", false, null,
                                0, 0), 2, 200)), true),
                new Scenario("S11", "status question in a channel", 11, false, false, List.of(),
                        List.of(reply(mention(SAI, "<@" + BOT + "> are you connected?", Expect.REPLY, "REPLIED", false,
                                null), 2, 200)), true),
                new Scenario("S12", "Zer0 added to a channel, twice", 12, false, false, List.of(), List.of(
                        new Step(BOT, "", "member_joined_channel", Expect.INTRO, null, false, null, 1, 0),
                        new Step(BOT, "", "member_joined_channel", Expect.SILENT, null, false, null, 0, 0)), false),
                new Scenario("S13", "channel set Off on the page", 13, false, true, List.of(),
                        List.of(mention(SAI, "<@" + BOT + "> refund window?", Expect.OFF_NOTE, "OFF", false, null)),
                        false));
    }

    public static Stream<Scenario> scripted() {
        return all().stream();
    }

    public static Stream<Scenario> live() {
        return all().stream().filter(Scenario::live);
    }

    private static Step message(String user, String text, Expect expect, String outcome, boolean judged,
            String verdict) {
        return new Step(user, text, "message", expect, outcome, judged, verdict, 0, 0);
    }

    private static Step mention(String user, String text, Expect expect, String outcome, boolean judged,
            String verdict) {
        return new Step(user, text, "app_mention", expect, outcome, judged, verdict, 0, 0);
    }

    private static Step reply(Step s, int maxLines, int maxChars) {
        return new Step(s.user(), s.text(), s.type(), s.expect(), s.outcome(), s.judged(), s.verdict(), maxLines,
                maxChars);
    }

    private static List<Line> plus(List<Line> lines, Line more) {
        List<Line> out = new ArrayList<>(lines);
        out.add(more);
        return List.copyOf(out);
    }

    // ---- seeding ----

    /** Empties what a scenario leaves behind: turns, conversations, channel settings, quiet threads, fake Slack. */
    public static void reset(JdbcClient jdbc, FakeSlackServer slack) {
        jdbc.sql("TRUNCATE feedback, turn, conversation, channel_setting, quiet_thread RESTART IDENTITY CASCADE").update();
        IdentityData.reset(jdbc);
        slack.reset();
        slack.names.putAll(NAMES);
    }

    /**
     * The world before the event: Zer0's earlier reply as a conversation with a REPLIED turn (asked by the thread's
     * first author) and every thread message in the fake Slack; the Off switch when the scenario has it.
     */
    public static void seed(Scenario s, JdbcClient jdbc, FakeSlackServer slack, ChannelSettings settings) {
        if (s.off()) {
            settings.touch(s.channel(), TEAM, "manners-" + s.id().toLowerCase());
            settings.setMode(s.channel(), "off", "zer0:test-admin");
        }
        if (s.thread().isEmpty()) {
            return;
        }
        List<SlackApi.Message> messages = new ArrayList<>();
        for (int i = 0; i < s.thread().size(); i++) {
            Line line = s.thread().get(i);
            boolean zer0 = line.user().equals(BOT);
            messages.add(new SlackApi.Message(s.lineTs(i), line.user(), zer0 ? BOT_ID : null, line.text()));
        }
        slack.thread(s.threadTs(), messages.toArray(SlackApi.Message[]::new));
        int answer = indexOfZer0(s.thread());
        Line asked = s.thread().get(answer - 1);
        long conversation = jdbc.sql("""
                        INSERT INTO conversation (channel_id, thread_ts, is_dm, channel_private)
                        VALUES (?, ?, false, false) RETURNING id""")
                .param(s.channel()).param(s.threadTs()).query(Long.class).single();
        jdbc.sql("""
                        INSERT INTO turn (conversation_id, slack_user_id, question, reply, outcome, reply_ts)
                        VALUES (?, ?, ?, ?, 'REPLIED', ?)""")
                .param(conversation).param(asked.user()).param(clean(asked.text()))
                .param(s.thread().get(answer).text()).param(s.lineTs(answer)).update();
    }

    private static int indexOfZer0(List<Line> thread) {
        for (int i = 1; i < thread.size(); i++) {
            if (thread.get(i).user().equals(BOT)) {
                return i;
            }
        }
        throw new IllegalArgumentException("a seeded thread needs Zer0's reply after the question");
    }

    private static String clean(String text) {
        return text.replaceAll("<@[A-Z0-9]+>", " ").replaceAll("\\s+", " ").strip();
    }

    // ---- events ----

    /**
     * The {@code event_callback} body for step {@code n}, like Slack sends it. A message in a seeded thread is also
     * added to the fake Slack's thread first, as {@code conversations.replies} would show it.
     */
    public static String envelope(Scenario s, int n, FakeSlackServer slack) {
        Step step = s.steps().get(n);
        JsonObject event = new JsonObject();
        event.addProperty("type", step.type());
        event.addProperty("channel", s.channel());
        event.addProperty("user", step.user());
        if ("member_joined_channel".equals(step.type())) {
            event.addProperty("channel_type", "C");
            event.addProperty("team", TEAM);
            event.addProperty("event_ts", s.stepTs(n));
        } else {
            event.addProperty("ts", s.stepTs(n));
            event.addProperty("text", step.text());
            event.addProperty("team", TEAM);
            if (s.dm()) {
                event.addProperty("channel_type", "im");
            } else if ("message".equals(step.type())) {
                event.addProperty("channel_type", "channel");
            }
            if (s.threadTs() != null) {
                event.addProperty("thread_ts", s.threadTs());
                List<SlackApi.Message> thread = new ArrayList<>(slack.thread(s.threadTs()));
                thread.add(new SlackApi.Message(s.stepTs(n), step.user(), null, step.text()));
                slack.thread(s.threadTs(), thread.toArray(SlackApi.Message[]::new));
            }
        }
        JsonObject envelope = new JsonObject();
        envelope.addProperty("type", "event_callback");
        envelope.addProperty("team_id", TEAM);
        envelope.addProperty("event_id", "Ev" + s.id() + "-" + n + "-" + System.nanoTime());
        envelope.add("event", event);
        return envelope.toString();
    }

    // ---- what Zer0 did ----

    /**
     * What Zer0 did in Slack for one event, read from the fake Slack calls made while it ran: messages posted,
     * updates, reactions and private notes in the scenario's channel.
     */
    public record Observed(List<FakeSlackServer.Call> posts, List<FakeSlackServer.Call> updates,
            List<FakeSlackServer.Call> reactions, List<FakeSlackServer.Call> ephemerals) {

        public static Observed since(FakeSlackServer slack, int from, String channel) {
            List<FakeSlackServer.Call> calls = slack.calls.subList(from, slack.calls.size()).stream()
                    .filter(c -> c.body().has("channel") && channel.equals(c.body().get("channel").getAsString()))
                    .toList();
            return new Observed(of(calls, "chat.postMessage"), of(calls, "chat.update"), of(calls, "reactions.add"),
                    of(calls, "chat.postEphemeral"));
        }

        private static List<FakeSlackServer.Call> of(List<FakeSlackServer.Call> calls, String method) {
            return calls.stream().filter(c -> c.method().equals(method)).toList();
        }

        /** The text people end up seeing: the last update of the status line, else the last post. */
        public String finalText() {
            if (!updates.isEmpty()) {
                return text(updates.get(updates.size() - 1));
            }
            return posts.isEmpty() ? null : text(posts.get(posts.size() - 1));
        }

        /** What Zer0 did, as one word: reply, ack/intro (a post without an answer), eyes, note, silent. */
        public String decision() {
            if (!posts.isEmpty()) {
                return updates.isEmpty() ? "post" : "reply";
            }
            if (!reactions.isEmpty()) {
                return "eyes";
            }
            return ephemerals.isEmpty() ? "silent" : "note";
        }

        public static String text(FakeSlackServer.Call c) {
            return c.body().has("text") ? c.body().get("text").getAsString() : "";
        }

        public static String threadTs(FakeSlackServer.Call c) {
            return c.body().has("thread_ts") ? c.body().get("thread_ts").getAsString() : null;
        }
    }

    /** Asserts that what Zer0 did in Slack for step {@code n} is what the table says. */
    public static void assertDid(Scenario s, int n, Observed o) {
        Step step = s.steps().get(n);
        String where = s.id() + " step " + (n + 1) + " \"" + step.text() + "\"";
        switch (step.expect()) {
            case REPLY -> {
                String thread = s.dm() ? s.threadTs() : s.threadTs() != null ? s.threadTs() : s.stepTs(n);
                assertThat(o.posts()).as(where + ": a reply is posted").isNotEmpty();
                assertThat(o.posts()).as(where + ": the reply is in the thread").allSatisfy(p ->
                        assertThat(Observed.threadTs(p)).isEqualTo(thread));
                assertThat(o.reactions()).as(where + ": no reaction with a reply").isEmpty();
                String text = o.finalText();
                assertThat(text).as(where + ": the answer").isNotBlank().isNotEqualTo("Thinking…");
                if (step.maxLines() > 0) {
                    assertThat(lines(text)).as(where + ": lines of \"" + text + "\"").isLessThanOrEqualTo(step.maxLines());
                }
                if (step.maxChars() > 0) {
                    assertThat(text.length()).as(where + ": characters of \"" + text + "\"")
                            .isLessThanOrEqualTo(step.maxChars());
                }
            }
            case SILENT -> {
                assertThat(o.posts()).as(where + ": no message").isEmpty();
                assertThat(o.updates()).as(where + ": no update").isEmpty();
                assertThat(o.reactions()).as(where + ": no reaction").isEmpty();
                assertThat(o.ephemerals()).as(where + ": no private note").isEmpty();
            }
            case EYES -> {
                assertThat(o.posts()).as(where + ": no message").isEmpty();
                assertThat(o.updates()).as(where + ": no update").isEmpty();
                assertThat(o.reactions()).as(where + ": one 👀").singleElement().satisfies(r -> {
                    assertThat(r.body().get("name").getAsString()).isEqualTo("eyes");
                    assertThat(r.body().get("timestamp").getAsString()).isEqualTo(s.stepTs(n));
                });
            }
            case ACK -> {
                assertThat(o.posts()).as(where + ": one acknowledgement").singleElement().satisfies(p -> {
                    assertThat(Observed.threadTs(p)).isEqualTo(s.threadTs());
                    assertThat(Observed.text(p)).startsWith("OK, I'll");
                    assertThat(lines(Observed.text(p))).isEqualTo(1);
                });
                assertThat(o.updates()).as(where + ": the ack is not an answer").isEmpty();
                assertThat(o.reactions()).isEmpty();
            }
            case INTRO -> {
                assertThat(o.posts()).as(where + ": one intro line").singleElement().satisfies(p -> {
                    assertThat(Observed.threadTs(p)).as("top level").isNull();
                    assertThat(Observed.text(p)).startsWith("Hi, I'm Zer0");
                    assertThat(lines(Observed.text(p))).isEqualTo(1);
                });
                assertThat(o.updates()).isEmpty();
            }
            case OFF_NOTE -> {
                assertThat(o.posts()).as(where + ": no message").isEmpty();
                assertThat(o.updates()).as(where + ": no update").isEmpty();
                assertThat(o.reactions()).as(where + ": no reaction").isEmpty();
                assertThat(o.ephemerals()).as(where + ": one private note").singleElement().satisfies(e -> {
                    assertThat(Observed.text(e)).isEqualTo("An admin has switched me off in this channel.");
                    assertThat(e.body().get("user").getAsString()).isEqualTo(step.user());
                });
            }
        }
    }

    /** Turns logged so far. */
    public static long turns(JdbcClient jdbc) {
        return jdbc.sql("SELECT count(*) FROM turn").query(Long.class).single();
    }

    /** Asserts the decision was logged as the table says: one new turn with the outcome, or none. */
    public static void assertLogged(Scenario s, int n, JdbcClient jdbc, long turnsBefore) {
        Step step = s.steps().get(n);
        String where = s.id() + " step " + (n + 1);
        if (step.outcome() == null) {
            assertThat(turns(jdbc)).as(where + ": no turn").isEqualTo(turnsBefore);
            return;
        }
        assertThat(turns(jdbc)).as(where + ": one turn").isEqualTo(turnsBefore + 1);
        var row = jdbc.sql("SELECT t.outcome, t.slack_user_id, c.channel_id FROM turn t "
                + "JOIN conversation c ON c.id = t.conversation_id ORDER BY t.id DESC LIMIT 1").query().singleRow();
        assertThat(row.get("outcome")).as(where + ": turn outcome").isEqualTo(step.outcome());
        assertThat(row.get("slack_user_id")).as(where + ": turn author").isEqualTo(step.user());
        assertThat(row.get("channel_id")).as(where + ": turn channel").isEqualTo(s.channel());
    }

    /** Lines a person sees in a reply (blank lines do not count). */
    public static int lines(String text) {
        return text == null ? 0 : (int) text.lines().filter(l -> !l.isBlank()).count();
    }
}
