package com.zer0.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import com.zer0.agent.LlmClient.LlmException;
import com.zer0.agent.LlmClient.LlmSession;
import com.zer0.agent.LlmClient.LlmTurn;
import com.zer0.agent.LlmClient.StopReason;
import com.zer0.agent.LlmClient.ToolCall;
import com.zer0.agent.LlmClient.ToolSpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

class AddressClassifierTest {

    static final List<String> S1_THREAD = List.of(
            "Sai: <@UZER0> what's the refund window for monthly customers?",
            "Zer0: Monthly customers have 21 days.",
            "Sai: Vartika, I've updated the client proposal with that.");

    private static LlmClient answering(Supplier<LlmTurn> turn, AtomicReference<String> userSeen) {
        return new LlmClient() {
            @Override
            public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                throw new UnsupportedOperationException();
            }

            @Override
            public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                if (userSeen != null) {
                    userSeen.set(userText);
                }
                return turn.get();
            }
        };
    }

    private static LlmTurn toolTurn(Map<String, Object> input) {
        return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("t1", "classify_message", input)), 700, 40,
                "tool_calls");
    }

    private static AddressClassifier verdict(String action) {
        return new AddressClassifier(answering(() -> toolTurn(Map.of("action", action, "reason", " because. ")), null));
    }

    @Test
    void returnsTheModelsVerdictWithItsTokens() {
        AtomicReference<String> seen = new AtomicReference<>();
        var classifier = new AddressClassifier(answering(
                () -> toolTurn(Map.of("action", "silent", "reason", "Vartika thanks Sai.")), seen));

        var v = classifier.judge(S1_THREAD, "Vartika", "Thanks Sai", false);

        assertThat(v.action()).isEqualTo("silent");
        assertThat(v.reason()).isEqualTo("Vartika thanks Sai.");
        assertThat(v.inputTokens()).isEqualTo(700);
        assertThat(v.outputTokens()).isEqualTo(40);
        assertThat(seen.get()).contains("Zer0: Monthly customers have 21 days.")
                .contains("Zer0 was not @mentioned").endsWith("New message from Vartika:\nThanks Sai");
    }

    @Test
    void aReplyVerdictIsAReply() {
        assertThat(verdict("reply").judge(S1_THREAD, "Sai", "what about annual plans then", false).action())
                .isEqualTo("reply");
        assertThat(verdict("REPLY").judge(S1_THREAD, "Sai", "x", true).action()).isEqualTo("reply");
    }

    @Test
    void aMentionIsNeverSilent() {
        var v = verdict("silent").judge(S1_THREAD, "Vartika", "<@UVAR> the numbers are in the sheet <@UZER0>", true);
        assertThat(v.action()).isEqualTo("eyes");
        assertThat(v.inputTokens()).isEqualTo(700);
    }

    @Test
    void eyesWithoutAMentionIsSilent() {
        assertThat(verdict("eyes").judge(S1_THREAD, "Vartika", "nice", false).action()).isEqualTo("silent");
    }

    @Test
    void onlyTheLastEightThreadLinesAreSentOldestFirst() {
        AtomicReference<String> seen = new AtomicReference<>();
        var classifier = new AddressClassifier(answering(() -> toolTurn(Map.of("action", "silent", "reason", "r")),
                seen));
        List<String> lines = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            lines.add("Sai: line " + i);
        }
        classifier.judge(lines, "Sai", "ok", false);

        assertThat(seen.get()).doesNotContain("line 4\n").contains("line 5\n").contains("line 12\n");
        assertThat(seen.get().indexOf("line 5")).isLessThan(seen.get().indexOf("line 12"));
    }

    @Test
    void emptyThreadNullNamesAndAHugeMessageAreHandled() {
        AtomicReference<String> seen = new AtomicReference<>();
        var classifier = new AddressClassifier(answering(() -> toolTurn(Map.of("action", "reply", "reason", "r")),
                seen));
        var v = classifier.judge(null, null, "x".repeat(10_000), true);

        assertThat(v.action()).isEqualTo("reply");
        assertThat(seen.get()).contains("not in a thread").contains("New message from Someone:")
                .contains("Zer0 was @mentioned");
        assertThat(seen.get().length()).isLessThan(2_300);
    }

    @Test
    void noToolCallGivesTheDefaultButCountsTheTokens() {
        var classifier = new AddressClassifier(answering(
                () -> new LlmTurn(StopReason.END_TURN, "I'd stay silent.", List.of(), 650, 12, "stop"), null));

        var silent = classifier.judge(S1_THREAD, "Vartika", "Thanks Sai", false);
        assertThat(silent.action()).isEqualTo("silent");
        assertThat(silent.inputTokens()).isEqualTo(650);

        assertThat(classifier.judge(S1_THREAD, "Sai", "FYI <@UZER0> look", true).action()).isEqualTo("eyes");
    }

    @Test
    void anUnknownActionOrWrongToolOrMissingInputGivesTheDefault() {
        assertThat(verdict("maybe").judge(S1_THREAD, "Sai", "hm", false).action()).isEqualTo("silent");
        assertThat(verdict("maybe").judge(S1_THREAD, "Sai", "hm", true).action()).isEqualTo("eyes");

        var wrongTool = new AddressClassifier(answering(() -> new LlmTurn(StopReason.TOOL_USE, "",
                List.of(new ToolCall("t", "classify_reply", Map.of("action", "reply"))), 1, 1, "tool_calls"), null));
        assertThat(wrongTool.judge(S1_THREAD, "Sai", "hm", false).action()).isEqualTo("silent");

        Map<String, Object> noAction = new HashMap<>();
        noAction.put("reason", "r");
        var missing = new AddressClassifier(answering(() -> toolTurn(noAction), null));
        assertThat(missing.judge(S1_THREAD, "Sai", "hm", false).action()).isEqualTo("silent");

        var nullInput = new AddressClassifier(answering(() -> new LlmTurn(StopReason.TOOL_USE, "",
                List.of(new ToolCall("t", "classify_message", null)), 1, 1, "tool_calls"), null));
        assertThat(nullInput.judge(S1_THREAD, "Sai", "hm", true).action()).isEqualTo("eyes");
    }

    @Test
    void aFailedCallNeverThrowsAndCostsNothing() {
        var classifier = new AddressClassifier(answering(() -> {
            throw new LlmException("HTTP 500", "boom", null);
        }, null));

        var silent = classifier.judge(S1_THREAD, "Vartika", "Thanks Sai", false);
        assertThat(silent.action()).isEqualTo("silent");
        assertThat(silent.inputTokens()).isZero();
        assertThat(silent.outputTokens()).isZero();

        var eyes = classifier.judge(S1_THREAD, "Vartika", "<@UZER0> hm", true);
        assertThat(eyes.action()).isEqualTo("eyes");
        assertThat(eyes.inputTokens()).isZero();

        var npe = new AddressClassifier(answering(() -> {
            throw new NullPointerException();
        }, null));
        assertThat(npe.judge(S1_THREAD, "Sai", "x", false).action()).isEqualTo("silent");
        assertThat(new AddressClassifier(answering(() -> null, null)).judge(S1_THREAD, "Sai", "x", true).action())
                .isEqualTo("eyes");
    }

    @Test
    void sendsAStrictUnforcedClassifyMessageToolWithTheConfiguredModel() throws IOException {
        AtomicReference<String> sent = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            sent.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = """
                    {"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
                      "tool_calls":[{"id":"c1","type":"function","function":{"name":"classify_message",
                      "arguments":"{\\"action\\":\\"silent\\",\\"reason\\":\\"Talk between people.\\"}"}}]}}],
                     "usage":{"prompt_tokens":710,"completion_tokens":35}}""".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var client = new OpenAiCompatibleLlmClient(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/", "claude-haiku-5-5", "k");
            var v = new AddressClassifier(client).judge(S1_THREAD, "Vartika", "Thanks Sai", false);
            assertThat(v.action()).isEqualTo("silent");
            assertThat(v.inputTokens()).isEqualTo(710);

            JsonObject request = JsonParser.parseString(sent.get()).getAsJsonObject();
            assertThat(request.get("model").getAsString()).isEqualTo("claude-haiku-5-5");
            assertThat(request.get("tool_choice").getAsString()).isEqualTo("auto");
            JsonObject function = request.getAsJsonArray("tools").get(0).getAsJsonObject().getAsJsonObject("function");
            assertThat(function.get("name").getAsString()).isEqualTo("classify_message");
            assertThat(function.get("strict").getAsBoolean()).isTrue();
            JsonObject params = function.getAsJsonObject("parameters");
            assertThat(params.get("additionalProperties").getAsBoolean()).isFalse();
            assertThat(params.getAsJsonArray("required").toString()).contains("action").contains("reason");
            assertThat(params.getAsJsonObject("properties").getAsJsonObject("action").getAsJsonArray("enum")
                    .toString()).isEqualTo("[\"reply\",\"silent\",\"eyes\"]");
        } finally {
            server.stop(0);
        }
    }

    /**
     * The real model on the Dec 2 cases (spec/roadmap.md › Phase 6, the judged scenarios). Needs ZER0_LIVE=1 and the
     * model settings from .env (ZER0_LLM_API_KEY; ZER0_LLM_BASE_URL defaults to router0, ZER0_LLM_MODEL to
     * claude-haiku-5-5).
     */
    @Nested
    @EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
    class Live {

        final AddressClassifier classifier = new AddressClassifier(new OpenAiCompatibleLlmClient(
                System.getenv().getOrDefault("ZER0_LLM_BASE_URL", "https://api.router0.smalltech.in/v1"),
                System.getenv().getOrDefault("ZER0_LLM_MODEL", "claude-haiku-5-5"),
                System.getenv("ZER0_LLM_API_KEY")));

        private AddressClassifier.Verdict judge(List<String> thread, String author, String message, boolean tagged) {
            var v = classifier.judge(thread, author, message, tagged);
            System.out.println("LIVE classify_message " + author + ": \"" + message + "\" -> " + v);
            assertThat(v.inputTokens()).as("the call must not fail").isPositive();
            return v;
        }

        @Test
        void s1ThanksSaiIsSilent() {
            assertThat(judge(S1_THREAD, "Vartika", "Thanks Sai", false).action()).isEqualTo("silent");
        }

        @Test
        void s2ThisTooIsSilent() {
            List<String> thread = List.of("Vartika: <@UZER0> find the latest homepage design doc",
                    "Zer0: Here it is: Homepage v3.", "Sai: Also look at the pricing page mock, Vartika");
            assertThat(judge(thread, "Vartika", "This too. Not bad I would say", false).action()).isEqualTo("silent");
        }

        @Test
        void s5APassingTagWithNoRequestIsEyes() {
            assertThat(judge(S1_THREAD, "Vartika", "<@UVAR> the numbers are in the sheet <@UZER0>", true).action())
                    .isEqualTo("eyes");
        }

        @Test
        void s8AFollowUpToZer0IsAReply() {
            List<String> thread = S1_THREAD.subList(0, 2);
            assertThat(judge(thread, "Sai", "what about annual plans then", false).action()).isEqualTo("reply");
        }
    }
}
