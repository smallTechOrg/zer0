package com.zer0.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import com.zer0.agent.LlmClient.LlmSession;
import com.zer0.agent.LlmClient.LlmTurn;
import com.zer0.agent.LlmClient.StopReason;
import com.zer0.agent.LlmClient.ToolCall;
import com.zer0.agent.LlmClient.ToolResult;
import com.zer0.agent.LlmClient.ToolSpec;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Runtime model choice (spec/agent.md › "Decided: runtime model choice"): a session starts on the default model,
 * switches to the reasoning model after {@code escalate_after_rounds} tool rounds, {@code oneShot} always uses the
 * default, and each turn is priced at the model that produced it. Also the settings' validation rules.
 */
class RoutingLlmClientTest {

    static final ToolSpec TOOL = new ToolSpec("get_number", "Returns the secret number.", Map.of(), List.of(), false);
    static final List<ToolResult> RESULT = List.of(new ToolResult("c1", "42", false));

    /** A delegate that records the model of every call; each call uses 1000 input and 100 output tokens. */
    static final class Recording implements LlmClient {
        final List<String> calls = new CopyOnWriteArrayList<>();
        BigDecimal ownCost;

        @Override
        public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
            AtomicReference<String> model = new AtomicReference<>("own-model");
            return new LlmSession() {
                @Override
                public LlmTurn send(String userText) {
                    calls.add("send:" + model.get());
                    return turn();
                }

                @Override
                public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                    calls.add("results:" + model.get());
                    return turn();
                }

                @Override
                public void useModel(String m) {
                    model.set(m);
                }
            };
        }

        @Override
        public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
            calls.add("oneShot:own-model");
            return turn();
        }

        @Override
        public LlmTurn oneShot(String model, String systemPrompt, String userText, ToolSpec tool) {
            calls.add("oneShot:" + model);
            return turn();
        }

        LlmTurn turn() {
            return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("c1", "get_number", Map.of())), 1000,
                    100, "tool_use", ownCost);
        }
    }

    static ModelSettings.Snapshot settings(String def, String reasoning, int rounds) {
        return new ModelSettings.Snapshot(def, reasoning, rounds, ModelSettings.DEFAULT_PRICES);
    }

    @Test
    void aSessionStartsOnTheDefaultAndSwitchesToTheReasoningModelAfterTwoToolRounds() {
        Recording delegate = new Recording();
        var client = new RoutingLlmClient(delegate,
                () -> settings(ModelSettings.HAIKU, ModelSettings.SONNET, ModelSettings.DEFAULT_ESCALATE_AFTER_ROUNDS));
        LlmSession session = client.start("system", List.of(TOOL));
        LlmTurn first = session.send("question");
        LlmTurn round1 = session.sendToolResults(RESULT, null);
        LlmTurn round2 = session.sendToolResults(RESULT, null);
        LlmTurn round3 = session.sendToolResults(RESULT, "last step");
        assertThat(delegate.calls).containsExactly("send:claude-haiku-5-5", "results:claude-haiku-5-5",
                "results:claude-sonnet-5-5", "results:claude-sonnet-5-5");
        // Haiku 5.5 $1 / $5 and Sonnet 5.5 $3 / $15 per million tokens: each turn at its own model's price.
        assertThat(first.costUsd()).isEqualByComparingTo("0.0015");
        assertThat(round1.costUsd()).isEqualByComparingTo("0.0015");
        assertThat(round2.costUsd()).isEqualByComparingTo("0.0045");
        assertThat(round3.costUsd()).isEqualByComparingTo("0.0045");
        assertThat(first.inputTokens()).isEqualTo(1000);
        assertThat(first.toolCalls()).extracting(ToolCall::name).containsExactly("get_number");
    }

    @Test
    void oneShotAlwaysUsesTheDefaultModelAndIsPricedAtIt() {
        Recording delegate = new Recording();
        var client = new RoutingLlmClient(delegate, () -> settings(ModelSettings.HAIKU, ModelSettings.OPUS, 0));
        assertThat(client.oneShot("judge", "message", TOOL).costUsd()).isEqualByComparingTo("0.0015");
        assertThat(client.oneShot(ModelSettings.OPUS, "judge", "message", TOOL).costUsd())
                .isEqualByComparingTo("0.0075");
        assertThat(delegate.calls).containsExactly("oneShot:claude-haiku-5-5", "oneShot:claude-opus-5-5");
        assertThat(client.activeModel()).isEqualTo(ModelSettings.HAIKU);
        assertThat(client.costOf(1_000_000, 1_000_000)).isEqualByComparingTo("6");
    }

    @Test
    void noneNeverEscalatesAndZeroRoundsUsesTheReasoningModelFromTheStart() {
        Recording never = new Recording();
        LlmSession s = new RoutingLlmClient(never, () -> settings(ModelSettings.SONNET, null, 0)).start("s", List.of());
        s.send("q");
        for (int i = 0; i < 5; i++) {
            s.sendToolResults(RESULT, null);
        }
        assertThat(never.calls).hasSize(6).allMatch(c -> c.endsWith(":claude-sonnet-5-5"));

        Recording always = new Recording();
        s = new RoutingLlmClient(always, () -> settings(ModelSettings.HAIKU, ModelSettings.OPUS, 0)).start("s", List.of());
        s.send("q");
        s.sendToolResults(RESULT, null);
        assertThat(always.calls).containsExactly("send:claude-opus-5-5", "results:claude-opus-5-5");
    }

    @Test
    void theSessionKeepsTheSettingsItStartedWithAndAnExplicitModelWins() {
        Recording delegate = new Recording();
        AtomicReference<ModelSettings.Snapshot> current =
                new AtomicReference<>(settings(ModelSettings.HAIKU, ModelSettings.SONNET, 2));
        var client = new RoutingLlmClient(delegate, current::get);
        LlmSession s = client.start("s", List.of());
        s.send("q");
        current.set(settings(ModelSettings.OPUS, null, 2));
        s.sendToolResults(RESULT, null);
        // A new session (the next answer) picks up the change without a restart.
        client.start("s", List.of()).send("next");
        assertThat(delegate.calls).containsExactly("send:claude-haiku-5-5", "results:claude-haiku-5-5",
                "send:claude-opus-5-5");

        delegate.calls.clear();
        s = client.start("s", List.of());
        s.useModel(ModelSettings.SONNET);
        s.send("q");
        s.sendToolResults(RESULT, null);
        s.sendToolResults(RESULT, null);
        assertThat(delegate.calls).containsExactly("send:claude-sonnet-5-5", "results:claude-sonnet-5-5",
                "results:claude-sonnet-5-5");
    }

    @Test
    void anUnpricedModelLeavesTheCostUnknownAndAKnownCostIsKept() {
        Recording delegate = new Recording();
        var client = new RoutingLlmClient(delegate, () -> settings("claude-haiku-4-5", null, 2));
        assertThat(client.start("s", List.of()).send("q").costUsd()).isNull();
        assertThat(client.costOf(10, 10)).isNull();

        delegate.ownCost = new BigDecimal("0.123");
        assertThat(client.oneShot("s", "u", TOOL).costUsd()).isEqualByComparingTo("0.123");
        // The 6-argument constructor (existing callers) leaves the cost unknown.
        assertThat(new LlmTurn(StopReason.END_TURN, "", List.of(), 1, 1, "end_turn").costUsd()).isNull();
    }

    @Test
    void onlyTheThreeClaudeModelsAndSaneNumbersAreAllowed() {
        assertThat(ModelSettings.valid(ModelSettings.KEY_DEFAULT, "claude-haiku-5-5")).isTrue();
        assertThat(ModelSettings.valid(ModelSettings.KEY_DEFAULT, "claude-opus-5-5")).isTrue();
        assertThat(ModelSettings.valid(ModelSettings.KEY_DEFAULT, "none")).isFalse();
        assertThat(ModelSettings.valid(ModelSettings.KEY_DEFAULT, "gpt-5")).isFalse();
        assertThat(ModelSettings.valid(ModelSettings.KEY_DEFAULT, "")).isFalse();
        assertThat(ModelSettings.valid(ModelSettings.KEY_DEFAULT, null)).isFalse();
        assertThat(ModelSettings.valid(ModelSettings.KEY_REASONING, "none")).isTrue();
        assertThat(ModelSettings.valid(ModelSettings.KEY_REASONING, "claude-sonnet-4-5")).isFalse();
        assertThat(ModelSettings.valid(ModelSettings.KEY_ESCALATE, "0")).isTrue();
        assertThat(ModelSettings.valid(ModelSettings.KEY_ESCALATE, "20")).isTrue();
        assertThat(ModelSettings.valid(ModelSettings.KEY_ESCALATE, "21")).isFalse();
        assertThat(ModelSettings.valid(ModelSettings.KEY_ESCALATE, "-1")).isFalse();
        assertThat(ModelSettings.valid(ModelSettings.KEY_ESCALATE, "two")).isFalse();
        assertThat(ModelSettings.valid("price.claude-haiku-5-5.in", "0.8")).isTrue();
        assertThat(ModelSettings.valid("price.claude-haiku-5-5.in", "-1")).isFalse();
        // A price must be above zero: a free model would hide its spend from the monthly cap.
        assertThat(ModelSettings.valid("price.claude-haiku-5-5.in", "0")).isFalse();
        assertThat(ModelSettings.valid("price.claude-haiku-5-5.out", "0.000000")).isFalse();
        assertThat(ModelSettings.valid("price.claude-haiku-5-5.out", "0.000001")).isTrue();
        assertThat(ModelSettings.valid("price.claude-haiku-5-5.in", "1e9")).isFalse();
        assertThat(ModelSettings.valid("price.claude-haiku-5-5.in", "abc")).isFalse();
        assertThat(ModelSettings.valid("price.gpt-5.in", "1")).isFalse();
        assertThat(ModelSettings.valid("model.other", "x")).isFalse();

        assertThat(ModelSettings.envDefault(null)).isEqualTo("claude-haiku-5-5");
        assertThat(ModelSettings.envDefault("  ")).isEqualTo("claude-haiku-5-5");
        assertThat(ModelSettings.envDefault("gpt-4o")).isEqualTo("claude-haiku-5-5");
        assertThat(ModelSettings.envDefault("claude-sonnet-5-5")).isEqualTo("claude-sonnet-5-5");
    }

    /** Over HTTP: the OpenAI-compatible client sends each call's model and keeps one history across the switch. */
    @Test
    void theOpenAiCompatibleClientSwitchesModelMidSessionAndKeepsTheHistory() throws Exception {
        List<JsonObject> requests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.add(JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)).getAsJsonObject());
            byte[] body = """
                    {"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
                      "tool_calls":[{"id":"c1","type":"function","function":{"name":"get_number","arguments":"{}"}}]}}],
                     "usage":{"prompt_tokens":2000,"completion_tokens":200}}""".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var base = new OpenAiCompatibleLlmClient("http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "claude-haiku-5-5", "k");
            var client = new RoutingLlmClient(base, () -> settings(ModelSettings.HAIKU, ModelSettings.SONNET, 2));
            LlmSession s = client.start("system", List.of(TOOL));
            s.send("q");
            s.sendToolResults(RESULT, null);
            LlmTurn third = s.sendToolResults(RESULT, null);
            client.oneShot("judge", "m", TOOL);
            assertThat(requests).extracting(r -> r.get("model").getAsString()).containsExactly(
                    "claude-haiku-5-5", "claude-haiku-5-5", "claude-sonnet-5-5", "claude-haiku-5-5");
            // system, user, then assistant + tool per round: the reasoning model sees the whole history.
            assertThat(requests.get(2).getAsJsonArray("messages")).hasSize(6);
            assertThat(third.costUsd()).isEqualByComparingTo("0.009");
            assertThat(base.activeModel()).isEqualTo("claude-haiku-5-5");
        } finally {
            server.stop(0);
        }
    }

    /**
     * The real router0 models (spec/agent.md: "the slug of each is verified with one real call"): one cheap call on
     * each, then a session that starts on Haiku and continues on Sonnet after a tool round. Needs ZER0_LIVE=1 and
     * ZER0_LLM_API_KEY (ZER0_LLM_BASE_URL defaults to router0).
     */
    @Nested
    @EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
    class Live {

        final OpenAiCompatibleLlmClient base = new OpenAiCompatibleLlmClient(
                System.getenv().getOrDefault("ZER0_LLM_BASE_URL", "https://api.router0.smalltech.in/v1"),
                ModelSettings.HAIKU, System.getenv("ZER0_LLM_API_KEY"));

        @Test
        void everyOfferedModelAnswersThroughRouter0() {
            for (String model : ModelSettings.MODELS) {
                var client = new RoutingLlmClient(base, () -> settings(model, null, 2));
                LlmTurn turn = client.oneShot("Call get_number to answer.", "What is the secret number?", TOOL);
                System.out.println("LIVE " + model + " oneShot -> " + turn.stopReason() + " tools="
                        + turn.toolCalls().size() + " in=" + turn.inputTokens() + " out=" + turn.outputTokens()
                        + " cost=" + turn.costUsd());
                assertThat(turn.inputTokens()).as(model).isPositive();
                assertThat(turn.costUsd()).as(model).isPositive();
            }
        }

        @Test
        void aRealSessionContinuesOnTheReasoningModelAfterAToolRound() {
            var client = new RoutingLlmClient(base, () -> settings(ModelSettings.HAIKU, ModelSettings.SONNET, 1));
            LlmSession s = client.start("You must call get_number before answering. Answer with the number only.",
                    List.of(TOOL));
            LlmTurn first = s.send("What is the secret number?");
            assertThat(first.toolCalls()).as("Haiku calls the tool").isNotEmpty();
            LlmTurn second = s.sendToolResults(
                    List.of(new ToolResult(first.toolCalls().getFirst().id(), "4217", false)), null);
            System.out.println("LIVE haiku->sonnet: first cost=" + first.costUsd() + " second=\"" + second.text()
                    + "\" cost=" + second.costUsd());
            assertThat(second.text()).contains("4217");
            assertThat(first.costUsd()).isEqualByComparingTo(
                    ModelSettings.DEFAULT_PRICES.get(ModelSettings.HAIKU).cost(first.inputTokens(),
                            first.outputTokens()));
            assertThat(second.costUsd()).isEqualByComparingTo(
                    ModelSettings.DEFAULT_PRICES.get(ModelSettings.SONNET).cost(second.inputTokens(),
                            second.outputTokens()));
        }
    }
}
