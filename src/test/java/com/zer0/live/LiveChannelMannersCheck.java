package com.zer0.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonParser;
import com.zer0.agent.LlmClient;
import com.zer0.agent.OpenAiCompatibleLlmClient;
import com.zer0.slack.ChannelSettings;
import com.zer0.slack.SlackSignature;
import com.zer0.support.FakeMcpServer;
import com.zer0.support.FakeSlackServer;
import com.zer0.support.MannersScenarios;
import com.zer0.support.MannersScenarios.Observed;
import com.zer0.support.MannersScenarios.Scenario;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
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
 * The channel-manners scenarios S1, S2, S5–S11 with the real model through router0 (spec/roadmap.md › Phase 6): fake
 * Slack, a fake tools0 that knows the refund windows, the real Postgres test database. Prints each decision and reply
 * and checks reply / silent / 👀 and the length limits. Skipped unless ZER0_LIVE=1; reads ZER0_LLM_BASE_URL (default
 * router0), ZER0_LLM_MODEL (default claude-haiku-5-5) and ZER0_LLM_API_KEY from the environment:
 * {@code set -a && . ./.env && set +a && ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveChannelMannersCheck}.
 */
@EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(LiveChannelMannersCheck.RecordingModel.class)
class LiveChannelMannersCheck {

    static final String SECRET = "live-signing-secret";
    static final String BASE_URL = System.getenv().getOrDefault("ZER0_LLM_BASE_URL", "https://api.router0.smalltech.in/v1");
    static final String MODEL = System.getenv().getOrDefault("ZER0_LLM_MODEL", "claude-haiku-5-5");
    static final FakeSlackServer slack;
    static final FakeMcpServer tools0;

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

    /** The real model, with every one-shot call (judge, correction check) and its answer recorded for the printout. */
    @TestConfiguration
    static class RecordingModel {
        static final List<String> oneShots = new CopyOnWriteArrayList<>();

        @Bean
        @Primary
        LlmClient recording() {
            LlmClient real = new OpenAiCompatibleLlmClient(BASE_URL, MODEL, System.getenv("ZER0_LLM_API_KEY"));
            return new LlmClient() {
                @Override
                public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                    return real.start(systemPrompt, tools);
                }

                @Override
                public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                    try {
                        LlmTurn turn = real.oneShot(systemPrompt, userText, tool);
                        oneShots.add(tool.name() + " -> " + (turn.toolCalls().isEmpty() ? "(no tool call) " + turn.text()
                                : turn.toolCalls().get(0).input()));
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
        }
    }

    /** tools0's answer to any refund question: both windows, cited. */
    static com.google.gson.JsonObject refundPolicy(FakeMcpServer.Call call) {
        if (!call.tool().equals("ask_docs") && !call.tool().equals("search_docs") && !call.tool().equals("read_document")) {
            return FakeMcpServer.docsAnswer(call);
        }
        return FakeMcpServer.result(JsonParser.parseString("""
                {"interaction_id":41,"kind":"ANSWER",
                 "answer":"Monthly customers have *21 days* for a full refund [1]. Annual plans have *30 days*, pro-rated [1].",
                 "confidence":"HIGH","citations":[{"index":1,"document_id":7,"title":"Refund policy 2026",
                 "url":"https://docs.example/refund","quote":"Monthly: full refund within 21 days. Annual: 30 days, pro-rated."}],
                 "follow_ups":[],"suggested_people":[],"used_restricted":false,"cost_usd":0.01}""").getAsJsonObject(), false);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ChannelSettings settings;

    static List<Scenario> scenarios() {
        return MannersScenarios.live().toList();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void zer0KeepsItsChannelMannersWithTheRealModel(Scenario s) throws Exception {
        assertThat(System.getenv("ZER0_LLM_API_KEY")).as("ZER0_LLM_API_KEY must be set (source .env)").isNotBlank();
        MannersScenarios.reset(jdbc, slack);
        tools0.calls.clear();
        tools0.results = LiveChannelMannersCheck::refundPolicy;
        MannersScenarios.seed(s, jdbc, slack, settings);
        System.out.println("LIVE " + s + " (model " + MODEL + ")");
        s.thread().forEach(l -> System.out.println("LIVE   before  " + MannersScenarios.NAMES.get(l.user()) + ": "
                + l.text()));

        for (int n = 0; n < s.steps().size(); n++) {
            var step = s.steps().get(n);
            RecordingModel.oneShots.clear();
            int from = slack.calls.size();
            long turns = MannersScenarios.turns(jdbc);
            long started = System.nanoTime();

            send(MannersScenarios.envelope(s, n, slack));

            Observed did = Observed.since(slack, from, s.channel());
            String outcome = MannersScenarios.turns(jdbc) > turns ? jdbc.sql("SELECT outcome FROM turn ORDER BY id DESC LIMIT 1")
                    .query(String.class).single() : "(no turn)";
            System.out.println("LIVE   event   " + MannersScenarios.NAMES.get(step.user()) + ": " + step.text());
            System.out.println("LIVE   expect  " + step.expect() + " | did " + did.decision() + " | turn " + outcome
                    + " | " + (System.nanoTime() - started) / 1_000_000 + " ms");
            RecordingModel.oneShots.forEach(j -> System.out.println("LIVE   judge   " + j));
            if (did.finalText() != null) {
                System.out.println("LIVE   reply   " + did.finalText().replace("\n", "\n LIVE          "));
            }

            long judged = RecordingModel.oneShots.stream().filter(j -> j.startsWith("classify_message")).count();
            assertThat(judged).as(s.id() + " step " + (n + 1) + ": judge calls").isEqualTo(step.judged() ? 1 : 0);
            MannersScenarios.assertDid(s, n, did);
            MannersScenarios.assertLogged(s, n, jdbc, turns);
        }
    }

    private void send(String body) throws Exception {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        mvc.perform(post("/slack/events").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header(SlackSignature.TIMESTAMP_HEADER, ts)
                        .header(SlackSignature.SIGNATURE_HEADER,
                                SlackSignature.sign(SECRET, ts, body.getBytes(StandardCharsets.UTF_8))))
                .andExpect(status().isOk());
    }
}
