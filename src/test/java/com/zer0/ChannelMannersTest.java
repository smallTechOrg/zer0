package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zer0.agent.LlmClient;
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
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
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
 * The channel-manners scenarios S1–S13 (spec/roadmap.md › Phase 6) end to end through /slack/events, with a scripted
 * model: the judge ({@code classify_message}) answers the scenario's verdict, and must be called exactly where the
 * table says "yes" and nowhere else.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(ChannelMannersTest.ScriptedModel.class)
class ChannelMannersTest {

    static final String SECRET = "test-signing-secret";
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
        registry.add("zer0.slack.bot-token", () -> "xoxb-test");
        registry.add("zer0.slack.api-base", slack::apiBase);
        registry.add("zer0.model.anthropic-api-key", () -> "unused-by-the-scripted-model");
        registry.add("zer0.mcp.servers", () -> "tools0=" + tools0.url());
        registry.add("ZER0_MCP_TOKEN_TOOLS0", () -> "t0-mcp-test");
    }

    /**
     * Answers company questions through tools0 in one short line, status questions in one line; the judge answers
     * {@link #verdict}; the correction check always says "not a correction".
     */
    @TestConfiguration
    static class ScriptedModel {
        static final List<String> oneShots = new CopyOnWriteArrayList<>();
        static volatile String verdict;

        @Bean
        @Primary
        LlmClient scripted() {
            return new LlmClient() {
                @Override
                public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                    return new LlmSession() {
                        boolean annual;

                        @Override
                        public LlmTurn send(String userText) {
                            String q = userText.toLowerCase();
                            String last = q.substring(Math.max(0, q.lastIndexOf('\n')));
                            annual = last.contains("annual");
                            if (last.contains("refund") || annual) {
                                return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("c1",
                                        "tools0__ask_docs", Map.of("question", userText))), 100, 10, "tool_use");
                            }
                            return new LlmTurn(StopReason.END_TURN,
                                    "Yes, I'm here. I can check docs, sales, Linear, Trello and more. Just ask.",
                                    List.of(), 50, 5, "end_turn");
                        }

                        @Override
                        public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                            return new LlmTurn(StopReason.END_TURN, annual
                                    ? "Annual plans have *30 days* for a refund."
                                    : "Monthly customers have *21 days* to ask for a refund.", List.of(), 200, 20,
                                    "end_turn");
                        }
                    };
                }

                @Override
                public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                    oneShots.add(tool.name());
                    if ("classify_message".equals(tool.name())) {
                        if (verdict == null) {
                            throw new LlmException("unscripted", "the judge was not expected here", null);
                        }
                        return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("j", "classify_message",
                                Map.of("action", verdict, "reason", "scripted"))), 300, 12, "tool_use");
                    }
                    return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("k", tool.name(),
                            Map.of("is_correction", false, "correction", ""))), 100, 5, "tool_use");
                }
            };
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ChannelSettings settings;

    static List<Scenario> scenarios() {
        return MannersScenarios.all();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void zer0KeepsItsChannelManners(Scenario s) throws Exception {
        MannersScenarios.reset(jdbc, slack);
        tools0.calls.clear();
        tools0.results = FakeMcpServer::docsAnswer;
        MannersScenarios.seed(s, jdbc, slack, settings);

        for (int n = 0; n < s.steps().size(); n++) {
            var step = s.steps().get(n);
            ScriptedModel.oneShots.clear();
            ScriptedModel.verdict = step.verdict();
            int from = slack.calls.size();
            long turns = MannersScenarios.turns(jdbc);

            send(MannersScenarios.envelope(s, n, slack));

            Observed did = Observed.since(slack, from, s.channel());
            long judged = ScriptedModel.oneShots.stream().filter("classify_message"::equals).count();
            assertThat(judged).as(s.id() + " step " + (n + 1) + ": judge calls").isEqualTo(step.judged() ? 1 : 0);
            MannersScenarios.assertDid(s, n, did);
            MannersScenarios.assertLogged(s, n, jdbc, turns);
            if (step.expect() != MannersScenarios.Expect.REPLY) {
                assertThat(tools0.calls).as(s.id() + ": no agent is asked without a reply").isEmpty();
            }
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
