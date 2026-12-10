package com.zer0.proactive;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.agent.LlmClient;
import com.zer0.agent.LlmClient.LlmSession;
import com.zer0.agent.LlmClient.LlmTurn;
import com.zer0.agent.LlmClient.StopReason;
import com.zer0.agent.LlmClient.ToolCall;
import com.zer0.agent.LlmClient.ToolResult;
import com.zer0.agent.LlmClient.ToolSpec;
import com.zer0.agent.OpenAiCompatibleLlmClient;
import com.zer0.agent.Zer0Agent;
import com.zer0.config.Zer0Properties;
import com.zer0.mcp.AgentRegistry;
import com.zer0.mcp.McpClient;
import com.zer0.memory.BackgroundBudget;
import com.zer0.slack.ChannelSettings;
import com.zer0.support.FakeMcpServer;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/**
 * Unasked thread replies (SMA-191 Phase 9 `proactive` slice; spec/slack-teammate.md › "Proactive input"; spec/agent.md
 * › "(c) Proactive replies and nudges"): the code prefilter, the consider_message call, the read-only look-up, the
 * link check, the limits (per thread, per channel per day, 2 h gap) and the background budget. A scripted model and the
 * fake tools0; real Postgres. The nested {@code Live} class runs the real model (ZER0_LIVE=1).
 */
@SpringBootTest
@ActiveProfiles("test")
class ProactiveRepliesTest {

    static final Instant START = Instant.parse("2026-12-10T12:00:00Z");
    static final String ISSUE_URL = "https://linear.app/smalltech/issue/ENG-42";
    static final String LOGIN_REPLY = "<" + ISSUE_URL + "|ENG-42 Login fails on mobile Safari> is open, assigned to Ravi.";
    static final Zer0Properties.Model PRICES = new Zer0Properties.Model("k", "claude-haiku-5-5", null, null, null,
            new BigDecimal("1"), new BigDecimal("5"), 8);

    @Autowired
    JdbcClient jdbc;

    FakeMcpServer server;
    AgentRegistry registry;
    MutableClock clock;
    Scripted model;
    ChannelSettings channels;
    BackgroundBudget budget;
    ProactiveReplies replies;
    int seq;

    @BeforeEach
    void reset() throws Exception {
        jdbc.sql("TRUNCATE background_spend, channel_setting, quiet_thread").update();
        jdbc.sql("TRUNCATE conversation CASCADE").update();
        server = new FakeMcpServer();
        server.results = ProactiveRepliesTest::linearSearch;
        registry = new AgentRegistry(List.of(new McpClient("tools0", server.url(), "t")), Clock.systemUTC());
        clock = new MutableClock(START);
        model = new Scripted();
        model.consider = user -> consider("look_up", "existing_item", "login bug mobile");
        model.script = n -> n == 1 ? call("tools0__ask_docs", Map.of("question", "login bug mobile"))
                : text(LOGIN_REPLY);
        channels = new ChannelSettings(jdbc);
        build(new BigDecimal("50"));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    void build(BigDecimal cap) {
        budget = new BackgroundBudget(jdbc, cap, clock);
        Zer0Agent agent = new Zer0Agent(model, registry, PRICES, java.util.Set.of("tools0__linear_create_issue"),
                clock);
        replies = new ProactiveReplies(model, agent, channels, budget, jdbc, PRICES, clock, "claude-haiku-5-5");
    }

    /** tools0's search finds the Linear issue about the login bug. */
    static JsonObject linearSearch(FakeMcpServer.Call call) {
        JsonObject s = JsonParser.parseString("""
                {"hits":[{"document_id":42,"title":"ENG-42 Login fails on mobile Safari","source":"linear",
                 "url":"%s","snippet":"state: In Progress, assignee: Ravi"}]}""".formatted(ISSUE_URL))
                .getAsJsonObject();
        return FakeMcpServer.result(s, false);
    }

    String ts() {
        return clock.instant().getEpochSecond() + "." + String.format("%06d", ++seq);
    }

    ProactiveReplies.Candidate message(String channel, String thread, String text) {
        return new ProactiveReplies.Candidate(channel, thread, ts(), "UASHA", null, null, "Asha", text, false,
                new Zer0Agent.Memory("Purpose: mobile app support.", List.of("Ravi: users can't sign in on iOS")),
                new AgentRegistry.CallContext(null, null, "UASHA"));
    }

    ProactiveReplies.Candidate loginBug(String channel, String thread) {
        return message(channel, thread, "the login bug is back on mobile, same as last week");
    }

    List<Map<String, Object>> spend() {
        return jdbc.sql("SELECT kind, channel_id, model, input_tokens, output_tokens, cost_usd FROM background_spend "
                + "ORDER BY id").query().listOfRows();
    }

    /** What the wiring logs for a posted unasked reply: a PROACTIVE turn in the thread's conversation. */
    void logged(String channel, String thread, Instant at) {
        long id = jdbc.sql("""
                INSERT INTO conversation (channel_id, thread_ts, is_dm) VALUES (?, ?, false)
                ON CONFLICT (channel_id, thread_ts) DO UPDATE SET is_dm = false RETURNING id""")
                .param(channel).param(thread).query(Long.class).single();
        jdbc.sql("INSERT INTO turn (conversation_id, question, reply, outcome, created_at) VALUES (?, ?, ?, ?, ?)")
                .param(id).param("q").param("r").param(ProactiveReplies.TURN_OUTCOME)
                .param(OffsetDateTime.ofInstant(at, ZoneOffset.UTC)).update();
    }

    // ------------------------------------------------------------------ happy path

    @Test
    void theLoginBugThreadGetsOneReplyLinkingTheIssueFromTheSearchAndTheSpendIsRecorded() {
        String root = ts();
        ProactiveReplies.Decision d = replies.decide(loginBug("C1", root));

        assertThat(d.reason()).isEqualTo(ProactiveReplies.POSTED);
        ProactiveReplies.Result r = d.result();
        assertThat(r.channelId()).isEqualTo("C1");
        assertThat(r.threadTs()).isEqualTo(root); // a thread reply, never top-level
        assertThat(r.text()).isEqualTo(LOGIN_REPLY);
        assertThat(r.link()).isEqualTo(ISSUE_URL);
        assertThat(r.kind()).isEqualTo("existing_item");
        assertThat(r.query()).isEqualTo("login bug mobile");
        assertThat(r.lookup().outcome()).isEqualTo(Zer0Agent.Outcome.REPLIED);
        // the consider call: Haiku, the tool asked for, the thread and message as data
        assertThat(model.considerModels).containsExactly("claude-haiku-5-5");
        assertThat(model.considerTools).containsExactly("consider_message");
        assertThat(model.considerTexts.getFirst()).contains("Ravi: users can't sign in on iOS")
                .endsWith("New message from Asha:\nthe login bug is back on mobile, same as last week");
        // the look-up: read-only tools only, as the author, pinned to Haiku
        assertThat(model.sessionTools.getFirst()).containsExactly("tools0__ask_docs", "tools0__search_docs",
                "tools0__read_document");
        assertThat(model.sessionModels).containsExactly("claude-haiku-5-5");
        assertThat(model.sent.getFirst()).contains("Search for: login bug mobile").contains("answer exactly NONE");
        assertThat(server.calls).hasSize(1).first().satisfies(c -> {
            assertThat(c.tool()).isEqualTo("ask_docs");
            assertThat(c.arguments().get("asker_slack_id").getAsString()).isEqualTo("UASHA");
        });
        // background spend: the consider call and the look-up, kind proactive, priced
        List<Map<String, Object>> spend = spend();
        assertThat(spend).hasSize(2).allSatisfy(row -> {
            assertThat(row.get("kind")).isEqualTo(BackgroundBudget.PROACTIVE);
            assertThat(row.get("channel_id")).isEqualTo("C1");
            assertThat(row.get("model")).isEqualTo("claude-haiku-5-5");
        });
        assertThat((BigDecimal) spend.get(0).get("cost_usd")).isEqualByComparingTo("0.002000"); // 1500 in, 100 out
        assertThat(((Number) spend.get(1).get("input_tokens")).longValue()).isEqualTo(200);
        assertThat((BigDecimal) spend.get(1).get("cost_usd")).isEqualByComparingTo("0.000400");
        assertThat(replies.consider(loginBug("C1", root))).isEmpty(); // one per thread
    }

    @Test
    void aTopLevelMessageGetsItsReplyInItsOwnThread() {
        ProactiveReplies.Candidate top = loginBug("C1", null);

        assertThat(replies.consider(top)).get().extracting(ProactiveReplies.Result::threadTs)
                .isEqualTo(top.messageTs());
    }

    // ------------------------------------------------------------------ the prefilter: no model call at all

    @Test
    void theCodePrefilterSkipsWithoutAnyModelCall() throws Exception {
        String thread = ts();
        record Case(String reason, ProactiveReplies.Candidate c) {}
        ProactiveReplies.Candidate ok = loginBug("C1", thread);
        List<Case> cases = List.of(
                new Case(ProactiveReplies.NO_HOOK, message("C1", thread, "I think we should redesign the homepage")),
                new Case(ProactiveReplies.NO_HOOK, message("C1", thread, "nice, thanks <@URAVI1234>!")),
                new Case(ProactiveReplies.NO_HOOK, message("C1", thread, "bug?")), // a hook word but too short
                new Case(ProactiveReplies.NOISE, new ProactiveReplies.Candidate("C1", thread, ts(), null, "BTRELLO",
                        "bot_message", "Trello", "Card ENG-42 moved to Done", false, null, ok.context())),
                new Case(ProactiveReplies.NOISE, new ProactiveReplies.Candidate("C1", thread, ts(), "UASHA", null,
                        "channel_join", "Asha", "has joined the channel and the login bug", false, null,
                        ok.context())),
                new Case(ProactiveReplies.DM, loginBug("D1", thread)),
                new Case(ProactiveReplies.ADDRESSED, new ProactiveReplies.Candidate("C1", thread, ts(), "UASHA", null,
                        null, "Asha", ok.text(), true, null, ok.context())),
                new Case(ProactiveReplies.ADDRESSED, message("C1", thread, "zer0 the login bug is back on mobile")),
                new Case(ProactiveReplies.NO_IDENTITY, new ProactiveReplies.Candidate("C1", thread, ts(), "UASHA",
                        null, null, "Asha", ok.text(), false, null, null)),
                new Case(ProactiveReplies.EMPTY, message("C1", thread, "  ")),
                new Case(ProactiveReplies.EMPTY, null));
        for (Case k : cases) {
            assertThat(replies.decide(k.c()).reason()).as(String.valueOf(k.c())).isEqualTo(k.reason());
        }

        channels.setMode("CQ", ChannelSettings.QUIET, "USAI");
        channels.setMode("COFF", ChannelSettings.OFF, "USAI");
        channels.setThreadQuiet("C1", thread, true, "USAI");
        assertThat(replies.decide(loginBug("CQ", ts())).reason()).isEqualTo(ProactiveReplies.CHANNEL_NOT_ON);
        assertThat(replies.decide(loginBug("COFF", ts())).reason()).isEqualTo(ProactiveReplies.CHANNEL_NOT_ON);
        assertThat(replies.decide(loginBug("C1", thread)).reason()).isEqualTo(ProactiveReplies.THREAD_QUIET);

        build(BigDecimal.ZERO); // a cap of 0 turns background work off
        assertThat(replies.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.BUDGET);

        assertThat(model.considerTexts).isEmpty();
        assertThat(model.sessionTools).isEmpty();
        assertThat(spend()).isEmpty();
    }

    @Test
    void aConcreteHookIsALinkAnIdentifierOrANumberDateOrItemWordInAMessageOfSixWords() {
        assertThat(ProactiveReplies.hasHook("see https://example.com/x")).isTrue();
        assertThat(ProactiveReplies.hasHook("ENG-42 again")).isTrue();
        assertThat(ProactiveReplies.hasHook("that's #1234")).isTrue();
        assertThat(ProactiveReplies.hasHook("the login bug is back on mobile")).isTrue();
        assertThat(ProactiveReplies.hasHook("we said we would ship it by Friday")).isTrue();
        assertThat(ProactiveReplies.hasHook("the Acme renewal is around 40k this year")).isTrue();
        assertThat(ProactiveReplies.hasHook("I think we should redesign the homepage")).isFalse();
        assertThat(ProactiveReplies.hasHook("haha that is so true honestly man")).isFalse();
        assertThat(ProactiveReplies.hasHook("<@U0123456> <@U0987654> look at this one here")).isFalse();
        assertThat(ProactiveReplies.hasHook("the bug")).isFalse();
        assertThat(ProactiveReplies.hasHook(null)).isFalse();
    }

    // ------------------------------------------------------------------ the model's part and the link check

    @Test
    void whenTheCheckSaysNoneThereIsNoLookUpAndOnlyTheCheckIsPaid() {
        model.consider = user -> consider("none", "existing_item", "");

        ProactiveReplies.Decision d = replies.decide(message("C1", ts(),
                "I think we should redesign the homepage before the launch"));

        assertThat(d.reason()).isEqualTo(ProactiveReplies.CONSIDER_NONE);
        assertThat(d.result()).isNull();
        assertThat(model.sessionTools).isEmpty();
        assertThat(spend()).hasSize(1);
    }

    @Test
    void aReplyOfNoneOrWithAnInventedLinkOrTooLongIsDroppedButStillPaid() {
        Map<String, String> bad = Map.of(
                "NONE", ProactiveReplies.NOTHING_FOUND,
                "none.", ProactiveReplies.NOTHING_FOUND,
                "<https://linear.app/smalltech/issue/ENG-99|ENG-99> looks like the same bug.",
                ProactiveReplies.INVALID_REPLY, // a link no tool gave
                LOGIN_REPLY + " Also see <https://linear.app/smalltech/issue/ENG-7|ENG-7>.",
                ProactiveReplies.INVALID_REPLY, // one invented link among good ones
                "ENG-42 is open, assigned to Ravi.", ProactiveReplies.INVALID_REPLY, // no link at all
                LOGIN_REPLY + "\nIt was reopened on Monday.\nRavi is on it.", ProactiveReplies.INVALID_REPLY,
                "<!here> " + LOGIN_REPLY, ProactiveReplies.INVALID_REPLY);
        int n = 0;
        for (var e : bad.entrySet()) {
            model.script = k -> k == 1 ? call("tools0__search_docs", Map.of("query", "login")) : text(e.getKey());
            ProactiveReplies.Decision d = replies.decide(loginBug("C" + (++n), ts()));
            assertThat(d.reason()).as(e.getKey()).isEqualTo(e.getValue());
            assertThat(d.result()).as(e.getKey()).isNull();
        }
        assertThat(spend()).hasSize(2 * bad.size());
        // nothing was produced, so the limits are untouched
        model.script = k -> k == 1 ? call("tools0__search_docs", Map.of("query", "login")) : text(LOGIN_REPLY);
        assertThat(replies.consider(loginBug("C1", ts()))).isPresent();
    }

    @Test
    void theLinkCheckAcceptsOnlyLinksFromToolResults() {
        List<String> tools = List.of("{\"url\":\"https://linear.app/x/issue/ENG-1\"}\nhttps://docs.example/a?b=1&c=2");
        assertThat(ProactiveReplies.validLink("<https://linear.app/x/issue/ENG-1|ENG-1> is done.", tools))
                .contains("https://linear.app/x/issue/ENG-1");
        assertThat(ProactiveReplies.validLink("See https://linear.app/x/issue/ENG-1.", tools))
                .contains("https://linear.app/x/issue/ENG-1");
        assertThat(ProactiveReplies.validLink("<https://docs.example/a?b=1&amp;c=2|the doc>", tools))
                .contains("https://docs.example/a?b=1&c=2");
        assertThat(ProactiveReplies.validLink("<https://linear.app/x/issue/ENG-1/|ENG-1>", tools)).isPresent();
        assertThat(ProactiveReplies.validLink("<https://linear.app/x/issue/ENG-2|ENG-2>", tools)).isEmpty();
        assertThat(ProactiveReplies.validLink("<https://linear.app/x/issue/ENG-1|ENG-1>", List.of())).isEmpty();
        assertThat(ProactiveReplies.validLink("<https://linear.app/x/issue/ENG-1|x>" + "y".repeat(700), tools))
                .isEmpty();
        assertThat(ProactiveReplies.validLink("", tools)).isEmpty();
        assertThat(ProactiveReplies.validLink(null, null)).isEmpty();
    }

    @Test
    void theLinkCheckRefusesBroadcastsAndUserGroupPingsEvenWhenMasked() {
        List<String> tools = List.of("https://linear.app/x/issue/ENG-1");
        String link = "<https://linear.app/x/issue/ENG-1|ENG-1>";
        assertThat(ProactiveReplies.validLink(link + " is done.", tools)).isPresent();
        assertThat(ProactiveReplies.validLink("<!channel> " + link, tools)).isEmpty();
        assertThat(ProactiveReplies.validLink("<!subteam^S0123ABC|@devs> " + link, tools)).isEmpty();
        assertThat(ProactiveReplies.validLink("<!subteam^S0123ABC> " + link, tools)).isEmpty();
        // Masked forms: numeric entities, fullwidth and zero-width characters.
        assertThat(ProactiveReplies.validLink("&#60;!channel&#62; " + link, tools)).isEmpty();
        assertThat(ProactiveReplies.validLink("&#x3C;!subteam^S0123ABC> " + link, tools)).isEmpty();
        assertThat(ProactiveReplies.validLink("\uFF1C!here\uFF1E " + link, tools)).isEmpty();
        assertThat(ProactiveReplies.validLink("<!\u200Beveryone> " + link, tools)).isEmpty();
    }

    @Test
    void failuresNeverThrowAndPostNothing() {
        model.consider = user -> {
            throw new LlmClient.LlmException("RateLimitException", "429", null);
        };
        assertThat(replies.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.CONSIDER_FAILED);
        assertThat(spend()).isEmpty();

        model.consider = user -> new LlmTurn(StopReason.END_TURN, "I would look it up", List.of(), 1500, 100,
                "end_turn"); // no tool call
        assertThat(replies.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.CONSIDER_FAILED);
        assertThat(spend()).hasSize(1); // paid all the same

        model.consider = user -> consider("look_up", "existing_item", "login");
        model.script = k -> {
            throw new LlmClient.LlmException("APIConnectionException", "down", null);
        };
        assertThat(replies.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.LOOKUP_FAILED);

        server.results = c -> FakeMcpServer.result(JsonParser.parseString("{\"error\":\"down\"}").getAsJsonObject(),
                true);
        model.script = k -> k == 1 ? call("tools0__search_docs", Map.of("query", "login")) : text(LOGIN_REPLY);
        assertThat(replies.decide(loginBug("C1", ts())).reason()).as("an error result gives no links")
                .isEqualTo(ProactiveReplies.INVALID_REPLY);

        ProactiveReplies broken = new ProactiveReplies(model, null, channels, budget, null, PRICES, clock, null);
        assertThat(broken.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.FAILED);
    }

    // ------------------------------------------------------------------ limits

    @Test
    void atMostOnePerThreadThreePerChannelPerDayAndNoneWithinTwoHours() {
        String t1 = ts();
        assertThat(replies.decide(loginBug("C1", t1)).reason()).isEqualTo(ProactiveReplies.POSTED);
        assertThat(replies.decide(loginBug("C1", t1)).reason()).isEqualTo(ProactiveReplies.THREAD_LIMIT);
        clock.advance(Duration.ofMinutes(119));
        assertThat(replies.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.CHANNEL_GAP);
        assertThat(replies.decide(loginBug("C2", ts())).reason()).as("another channel")
                .isEqualTo(ProactiveReplies.POSTED);
        clock.advance(Duration.ofMinutes(2));
        assertThat(replies.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.POSTED);
        clock.advance(Duration.ofHours(2));
        assertThat(replies.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.POSTED); // 16:01 UTC, the third today
        clock.advance(Duration.ofHours(3));
        assertThat(replies.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.CHANNEL_DAY_LIMIT);
        clock.set(Instant.parse("2026-12-11T00:30:00Z")); // a new UTC day, > 2 h after the last one
        assertThat(replies.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.POSTED);
        assertThat(replies.decide(loginBug("C1", t1)).reason()).as("still one per thread, on any day")
                .isEqualTo(ProactiveReplies.THREAD_LIMIT);
    }

    @Test
    void theLimitsSurviveARestartThroughTheLoggedProactiveTurns() {
        String t1 = ts();
        logged("C1", t1, START.minus(Duration.ofDays(3)));
        build(new BigDecimal("50")); // a fresh instance: nothing in memory

        assertThat(replies.decide(loginBug("C1", t1)).reason()).isEqualTo(ProactiveReplies.THREAD_LIMIT);
        logged("C1", "999.000001", START.minus(Duration.ofMinutes(30)));
        assertThat(replies.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.CHANNEL_GAP);
        logged("C3", "1.1", START.minus(Duration.ofHours(11)));
        logged("C3", "1.2", START.minus(Duration.ofHours(8)));
        logged("C3", "1.3", START.minus(Duration.ofHours(5)));
        assertThat(replies.decide(loginBug("C3", ts())).reason()).isEqualTo(ProactiveReplies.CHANNEL_DAY_LIMIT);
        logged("C4", "1.1", START.minus(Duration.ofHours(13))); // yesterday (UTC)
        logged("C4", "1.2", START.minus(Duration.ofHours(11)));
        logged("C4", "1.3", START.minus(Duration.ofHours(8)));
        assertThat(replies.decide(loginBug("C4", ts())).reason()).isEqualTo(ProactiveReplies.POSTED);
        assertThat(model.considerTexts).hasSize(1); // limits are checked before the model
    }

    @Test
    void theBudgetStopsTheLookUpOnceTheCheckSpentTheLastOfIt() {
        build(new BigDecimal("0.001"));
        ProactiveReplies.Decision d = replies.decide(loginBug("C1", ts())); // the check costs 0.002

        assertThat(d.reason()).isEqualTo(ProactiveReplies.BUDGET);
        assertThat(model.sessionTools).isEmpty();
        assertThat(spend()).hasSize(1);
        assertThat(replies.decide(loginBug("C1", ts())).reason()).isEqualTo(ProactiveReplies.BUDGET);
        assertThat(model.considerTexts).hasSize(1);
    }

    // ------------------------------------------------------------------ the scripted model

    static LlmTurn consider(String action, String kind, String query) {
        return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("k", "consider_message",
                Map.of("action", action, "kind", kind, "query", query))), 1500, 100, "tool_use");
    }

    static LlmTurn call(String tool, Map<String, Object> input) {
        return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("c", tool, input)), 100, 20, "tool_use");
    }

    static LlmTurn text(String text) {
        return new LlmTurn(StopReason.END_TURN, text, List.of(), 100, 20, "end_turn");
    }

    static final class Scripted implements LlmClient {
        volatile Function<String, LlmTurn> consider;
        volatile IntFunction<LlmTurn> script;
        final List<String> considerTexts = new CopyOnWriteArrayList<>();
        final List<String> considerModels = new CopyOnWriteArrayList<>();
        final List<String> considerTools = new CopyOnWriteArrayList<>();
        final List<List<String>> sessionTools = new CopyOnWriteArrayList<>();
        final List<String> sessionModels = new CopyOnWriteArrayList<>();
        final List<String> sent = new CopyOnWriteArrayList<>();

        @Override
        public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
            sessionTools.add(tools.stream().map(ToolSpec::name).toList());
            AtomicInteger n = new AtomicInteger();
            return new LlmSession() {
                @Override
                public LlmTurn send(String userText) {
                    sent.add(userText);
                    return script.apply(n.incrementAndGet());
                }

                @Override
                public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                    return script.apply(n.incrementAndGet());
                }

                @Override
                public void useModel(String model) {
                    sessionModels.add(model);
                }
            };
        }

        @Override
        public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
            return oneShot(null, systemPrompt, userText, tool);
        }

        @Override
        public LlmTurn oneShot(String model, String systemPrompt, String userText, ToolSpec tool) {
            considerTexts.add(userText);
            considerModels.add(String.valueOf(model));
            considerTools.add(tool.name());
            return consider.apply(userText);
        }
    }

    static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        void set(Instant at) {
            now = at;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    // ------------------------------------------------------------------ live

    /**
     * The real model on both steps, with the fake tools0 (spec/roadmap.md › Phase 9 user test): "the login bug is
     * back on mobile" while a Linear issue about it exists → one reply linking the issue; an opinion → nothing. Needs
     * ZER0_LIVE=1 and ZER0_LLM_API_KEY (ZER0_LLM_BASE_URL defaults to router0, ZER0_LLM_MODEL to claude-haiku-5-5).
     */
    @Nested
    @EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
    class Live {

        ProactiveReplies live() {
            var env = System.getenv();
            assertThat(env.get("ZER0_LLM_API_KEY")).as("ZER0_LLM_API_KEY must be set (source .env)").isNotBlank();
            String modelName = env.getOrDefault("ZER0_LLM_MODEL", "claude-haiku-5-5");
            LlmClient real = new OpenAiCompatibleLlmClient(
                    env.getOrDefault("ZER0_LLM_BASE_URL", "https://api.router0.smalltech.in/v1"), modelName,
                    env.get("ZER0_LLM_API_KEY"));
            budget = new BackgroundBudget(jdbc, new BigDecimal("50"), clock);
            Zer0Agent agent = new Zer0Agent(real, registry, PRICES, java.util.Set.of(), clock);
            return new ProactiveReplies(real, agent, channels, budget, jdbc, PRICES, clock, modelName);
        }

        ProactiveReplies.Candidate thread(String text, List<String> lines) {
            return new ProactiveReplies.Candidate("CLIVE", null, ts(), "UASHA", null, null, "Asha", text, false,
                    new Zer0Agent.Memory("Purpose: smallTech's mobile app; bugs are tracked in Linear.", lines),
                    new AgentRegistry.CallContext(null, null, "UASHA"));
        }

        @Test
        void theLoginBugGetsOneReplyLinkingTheIssue() {
            server.results = call -> call.tool().equals("ask_docs")
                    ? FakeMcpServer.result(JsonParser.parseString("""
                            {"kind":"ANSWER","answer":"Linear issue ENG-42 'Login fails on mobile Safari' is In \
                            Progress, assigned to Ravi.","confidence":"HIGH","citations":[{"index":1,
                             "title":"ENG-42 Login fails on mobile Safari","url":"%s",
                             "quote":"Login fails on mobile Safari after the 2.3 release"}]}""".formatted(ISSUE_URL))
                            .getAsJsonObject(), false)
                    : linearSearch(call);
            ProactiveReplies.Decision d = live().decide(thread("the login bug is back on mobile",
                    List.of("Ravi: anyone else seeing sign-in failures on iPhone?")));
            System.out.println("LIVE login bug -> " + d.reason() + " tools=" + server.calls.stream()
                    .map(FakeMcpServer.Call::tool).toList() + "\n" + (d.result() == null ? "" : d.result().text()));

            assertThat(d.reason()).isEqualTo(ProactiveReplies.POSTED);
            assertThat(d.result().link()).isEqualTo(ISSUE_URL);
            assertThat(d.result().text().lines().filter(l -> !l.isBlank()).count()).isLessThanOrEqualTo(2);
            assertThat(spend()).hasSizeGreaterThanOrEqualTo(2).allSatisfy(r -> assertThat(r.get("kind"))
                    .isEqualTo(BackgroundBudget.PROACTIVE));
        }

        @Test
        void anOpinionGetsNothing() {
            ProactiveReplies replies = live();
            // the spec's opinion never reaches the model; one with a hook word does, and the model says none
            assertThat(replies.decide(thread("I think we should redesign the homepage", List.of())).reason())
                    .isEqualTo(ProactiveReplies.NO_HOOK);
            ProactiveReplies.Decision d = replies.decide(thread(
                    "I think we should redesign the homepage before the launch, it feels dated", List.of()));
            System.out.println("LIVE opinion -> " + d.reason());
            assertThat(d.result()).isNull();
            assertThat(d.reason()).isIn(ProactiveReplies.CONSIDER_NONE, ProactiveReplies.NOTHING_FOUND);
        }
    }
}
