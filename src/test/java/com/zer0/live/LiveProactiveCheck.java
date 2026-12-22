package com.zer0.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.agent.LlmClient;
import com.zer0.agent.ModelSettings;
import com.zer0.agent.OpenAiCompatibleLlmClient;
import com.zer0.agent.RoutingLlmClient;
import com.zer0.slack.SlackSignature;
import com.zer0.support.FakeMcpServer;
import com.zer0.support.FakeSlackServer;
import com.zer0.support.IdentityData;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Proactive input (Phase 9) with the real model through router0, end to end through /slack/events with signed events
 * (spec/roadmap.md › Phase 9 › User test): in a thread about sign-in failures, "the login bug is back on mobile" while a
 * Linear issue about it exists in the fake tools0 → exactly one thread reply linking the issue and a PROACTIVE turn;
 * "I think we should redesign the homepage" → nothing (also when it names "the launch next week", so the real model's
 * check decides). Fake Slack, fake tools0, the real Postgres test database; the
 * real model sits behind RoutingLlmClient, so the default model (ZER0_LLM_MODEL, claude-haiku-5-5 by default) is the one
 * used. Skipped unless ZER0_LIVE=1; reads ZER0_LLM_BASE_URL (default router0), ZER0_LLM_MODEL and ZER0_LLM_API_KEY:
 * {@code set -a && . ./.env && set +a && ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveProactiveCheck}.
 */
@EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(LiveProactiveCheck.RecordingModel.class)
class LiveProactiveCheck {

    static final String SECRET = "live-signing-secret";
    static final String BASE_URL = System.getenv().getOrDefault("ZER0_LLM_BASE_URL", "https://api.router0.smalltech.in/v1");
    static final String MODEL = System.getenv().getOrDefault("ZER0_LLM_MODEL", "claude-haiku-5-5");
    static final String ISSUE_URL = "https://linear.app/smalltech/issue/ENG-42/login-fails-on-mobile-safari";
    static final String ASHA = "UASHA";
    static final String RAVI = "URAVI";
    static final FakeSlackServer slack;
    static final FakeMcpServer tools0;
    private static final AtomicInteger IDS = new AtomicInteger();

    static {
        try {
            slack = new FakeSlackServer();
            tools0 = new FakeMcpServer();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        slack.close();
        tools0.close();
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
        registry.add("zer0.slack.signing-secret", () -> SECRET);
        registry.add("zer0.slack.bot-token", () -> "xoxb-live-check");
        registry.add("zer0.slack.api-base", slack::apiBase);
        registry.add("zer0.slack.hold-open-seconds", () -> 150);
        registry.add("zer0.model.base-url", () -> BASE_URL);
        registry.add("zer0.model.model", () -> MODEL);
        registry.add("zer0.model.api-key", () -> System.getenv("ZER0_LLM_API_KEY"));
        registry.add("zer0.mcp.servers", () -> "tools0=" + tools0.url());
        registry.add("ZER0_MCP_TOKEN_TOOLS0", () -> "t0-mcp-live-check");
    }

    /** The real model behind RoutingLlmClient, every one-shot call (consider_message) and its answer recorded. */
    @TestConfiguration
    static class RecordingModel {
        static final List<String> oneShots = new CopyOnWriteArrayList<>();

        @Bean
        @Primary
        LlmClient recording(ModelSettings settings) {
            LlmClient real = new OpenAiCompatibleLlmClient(BASE_URL, MODEL, System.getenv("ZER0_LLM_API_KEY"));
            LlmClient recording = new LlmClient() {
                @Override
                public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                    return real.start(systemPrompt, tools);
                }

                @Override
                public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                    return oneShot(null, systemPrompt, userText, tool);
                }

                @Override
                public LlmTurn oneShot(String model, String systemPrompt, String userText, ToolSpec tool) {
                    try {
                        LlmTurn turn = model == null ? real.oneShot(systemPrompt, userText, tool)
                                : real.oneShot(model, systemPrompt, userText, tool);
                        oneShots.add(tool.name() + " (" + model + ") -> " + (turn.toolCalls().isEmpty()
                                ? "(no tool call) " + turn.text() : turn.toolCalls().get(0).input()));
                        return turn;
                    } catch (RuntimeException e) {
                        oneShots.add(tool.name() + " -> failed: " + e.getMessage());
                        throw e;
                    }
                }

                @Override
                public java.math.BigDecimal costOf(long inputTokens, long outputTokens) {
                    return real.costOf(inputTokens, outputTokens);
                }

                @Override
                public String activeModel() {
                    return real.activeModel();
                }

                @Override
                public Boolean ready() {
                    return real.ready();
                }
            };
            return new RoutingLlmClient(recording, settings::current);
        }
    }

    /**
     * tools0 knows the Linear issue about the login bug: a search or question about login / sign-in finds it; anything
     * else finds nothing (so an unrelated look-up cannot borrow the issue's link).
     */
    static JsonObject linearWorld(FakeMcpServer.Call call) {
        String args = call.arguments() == null ? "" : call.arguments().toString().toLowerCase(java.util.Locale.ROOT);
        boolean aboutLogin = args.contains("login") || args.contains("sign") || args.contains("log in")
                || args.contains("auth");
        if (!aboutLogin && (call.tool().equals("search_docs") || call.tool().equals("ask_docs"))) {
            return FakeMcpServer.result(JsonParser.parseString(call.tool().equals("search_docs")
                    ? "{\"hits\":[],\"total\":0,\"truncated\":false,\"broadened\":true}"
                    : "{\"interaction_id\":52,\"kind\":\"NO_ANSWER\",\"answer\":\"Nothing in the documents covers "
                            + "this.\",\"confidence\":\"LOW\",\"citations\":[],\"follow_ups\":[],"
                            + "\"suggested_people\":[],\"used_restricted\":false,\"cost_usd\":0.0}").getAsJsonObject(),
                    false);
        }
        return switch (call.tool()) {
            case "search_docs" -> FakeMcpServer.result(JsonParser.parseString("""
                    {"hits":[{"document_id":42,"title":"ENG-42 Login fails on mobile Safari","source":"linear",
                     "url":"%s","modified_at":"2026-12-09T10:00:00Z",
                     "snippet":"Login fails on mobile (iOS Safari) after the 2.3 release. State: In Progress. \
                    Assignee: Ravi."}],"total":1,"truncated":false,"broadened":false}""".formatted(ISSUE_URL))
                    .getAsJsonObject(), false);
            case "ask_docs" -> FakeMcpServer.result(JsonParser.parseString("""
                    {"interaction_id":51,"kind":"ANSWER","answer":"Linear issue ENG-42 'Login fails on mobile Safari' \
                    is In Progress, assigned to Ravi [1].","confidence":"HIGH","citations":[{"index":1,
                     "document_id":42,"title":"ENG-42 Login fails on mobile Safari","url":"%s",
                     "quote":"Login fails on mobile Safari after the 2.3 release"}],"follow_ups":[],
                     "suggested_people":[],"used_restricted":false,"cost_usd":0.01}""".formatted(ISSUE_URL))
                    .getAsJsonObject(), false);
            case "read_document" -> FakeMcpServer.result(JsonParser.parseString("""
                    {"document_id":42,"title":"ENG-42 Login fails on mobile Safari","source":"linear","url":"%s",
                     "text":"Login fails on mobile Safari after the 2.3 release. State: In Progress. Assignee: Ravi.",
                     "truncated":false}""".formatted(ISSUE_URL)).getAsJsonObject(), false);
            default -> FakeMcpServer.docsAnswer(call);
        };
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ModelSettings models;

    String channel;

    @BeforeEach
    void reset() {
        assertThat(System.getenv("ZER0_LLM_API_KEY")).as("ZER0_LLM_API_KEY must be set (source .env)").isNotBlank();
        jdbc.sql("TRUNCATE feedback, turn, conversation, channel_setting, quiet_thread, slack_message, channel_brief, "
                + "background_spend, tracked_item, app_setting RESTART IDENTITY CASCADE").update();
        models.refresh();
        IdentityData.reset(jdbc);
        slack.reset();
        slack.names.put(ASHA, "Asha");
        slack.names.put(RAVI, "Ravi");
        slack.emails.put(ASHA, "asha@smalltech.in");
        slack.emails.put(RAVI, "ravi@smalltech.in");
        tools0.calls.clear();
        tools0.readTools = true;
        tools0.linearIssues.put("ENG-42", JsonParser.parseString("""
                {"identifier":"ENG-42","title":"Login fails on mobile Safari","url":"%s","state":"In Progress",
                 "state_type":"started","assignee_email":"ravi@smalltech.in","updated_at":"2026-12-09T10:00:00Z",
                 "due_date":null}""".formatted(ISSUE_URL)).getAsJsonObject());
        tools0.results = LiveProactiveCheck::linearWorld;
        RecordingModel.oneShots.clear();
        channel = "CLIVEPRO" + IDS.incrementAndGet();
        // Roles decide; Asha and Ravi are linked teammates with viewer on tools0.
        String boss = IdentityData.user(jdbc, "boss@smalltech.in");
        IdentityData.member(jdbc, "smalltech", boss, "owner");
        jdbc.sql("UPDATE tenant SET had_owner = true WHERE slug = 'smalltech'").update();
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES ('T1', 'smalltech') ON CONFLICT DO NOTHING")
                .update();
        for (String[] p : List.of(new String[] {ASHA, "asha@smalltech.in"}, new String[] {RAVI, "ravi@smalltech.in"})) {
            String id = IdentityData.user(jdbc, p[1]);
            IdentityData.member(jdbc, "smalltech", id, "member");
            IdentityData.role(jdbc, "smalltech", id, "tools0", "viewer");
            jdbc.sql("INSERT INTO slack_user_link (team_id, slack_user_id, user_id) VALUES ('T1', ?, ?)").param(p[0])
                    .param(id).update();
        }
    }

    @Test
    void theLoginBugGetsOneThreadReplyLinkingTheIssue() throws Exception {
        String root = ts();
        send(message(channel, RAVI, root, null, "anyone else seeing sign-in failures on iPhone?"));
        long started = System.nanoTime();
        send(message(channel, ASHA, ts(), root, "the login bug is back on mobile"));
        long ms = (System.nanoTime() - started) / 1_000_000;

        var posts = slack.calls("chat.postMessage");
        print("the login bug is back on mobile", ms);

        assertThat(posts).as("exactly one unasked reply").hasSize(1);
        JsonObject body = posts.get(0).body();
        assertThat(body.get("thread_ts").getAsString()).as("in the thread, never top level").isEqualTo(root);
        String text = body.get("text").getAsString();
        assertThat(text).contains("linear.app/smalltech/issue/ENG-42");
        assertThat(text.lines().filter(l -> !l.isBlank()).count()).as("at most 2 lines").isLessThanOrEqualTo(2);
        assertThat(jdbc.sql("SELECT outcome FROM turn").query(String.class).list()).containsExactly("PROACTIVE");
        assertThat(jdbc.sql("SELECT reply FROM turn").query(String.class).single()).isEqualTo(text);
        assertThat(jdbc.sql("SELECT count(*) FROM background_spend WHERE kind = 'proactive' AND model = ?")
                .param(MODEL).query(Long.class).single()).as("spend recorded on the default model").isPositive();
    }

    @Test
    void anOpinionGetsNothing() throws Exception {
        String root = ts();
        send(message(channel, RAVI, root, null, "what should we focus on next quarter?"));
        long started = System.nanoTime();
        send(message(channel, ASHA, ts(), root, "I think we should redesign the homepage"));
        long ms = (System.nanoTime() - started) / 1_000_000;
        print("I think we should redesign the homepage", ms);

        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(slack.calls("chat.update")).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM turn WHERE outcome = 'PROACTIVE'").query(Long.class).single())
                .isZero();
    }

    @Test
    void anOpinionThatNamesALaunchStillGetsNothing() throws Exception {
        String root = ts();
        send(message(channel, RAVI, root, null, "what should we focus on next quarter?"));
        long started = System.nanoTime();
        // A concrete-sounding word ("launch next week") passes the prefilter: the real model decides.
        send(message(channel, ASHA, ts(), root, "I think we should redesign the homepage before the launch next week"));
        long ms = (System.nanoTime() - started) / 1_000_000;
        print("I think we should redesign the homepage before the launch next week", ms);

        assertThat(RecordingModel.oneShots).as("the real consider_message check ran").isNotEmpty();
        assertThat(slack.calls("chat.postMessage")).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM turn WHERE outcome = 'PROACTIVE'").query(Long.class).single())
                .isZero();
    }

    private void print(String message, long ms) {
        System.out.println("LIVE proactive (model " + MODEL + ") Asha: " + message + " | " + ms + " ms");
        RecordingModel.oneShots.forEach(j -> System.out.println("LIVE   check   " + j));
        System.out.println("LIVE   tools   " + tools0.calls.stream().map(FakeMcpServer.Call::tool).toList());
        slack.calls("chat.postMessage").forEach(c -> System.out.println("LIVE   posted  "
                + c.body().get("text").getAsString().replace("\n", "\nLIVE           ")));
        if (slack.calls("chat.postMessage").isEmpty()) {
            System.out.println("LIVE   posted  (nothing)");
        }
    }

    private static String ts() {
        return Instant.now().getEpochSecond() + "." + String.format("%06d", IDS.incrementAndGet());
    }

    private void send(String event) throws Exception {
        String body = "{\"type\":\"event_callback\",\"team_id\":\"T1\",\"event_id\":\"EvLivePro" + IDS.incrementAndGet()
                + "\",\"event\":" + event + "}";
        String ts = String.valueOf(Instant.now().getEpochSecond());
        mvc.perform(post("/slack/events").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header(SlackSignature.TIMESTAMP_HEADER, ts)
                        .header(SlackSignature.SIGNATURE_HEADER,
                                SlackSignature.sign(SECRET, ts, body.getBytes(StandardCharsets.UTF_8))))
                .andExpect(status().isOk());
    }

    private static String message(String channel, String user, String ts, String threadTs, String text) {
        return "{\"type\":\"message\",\"channel_type\":\"channel\",\"channel\":\"" + channel + "\",\"user\":\"" + user
                + "\",\"ts\":\"" + ts + "\"" + (threadTs == null ? "" : ",\"thread_ts\":\"" + threadTs + "\"")
                + ",\"text\":\"" + text + "\"}";
    }
}
