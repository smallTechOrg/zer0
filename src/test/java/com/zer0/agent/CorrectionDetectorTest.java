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
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class CorrectionDetectorTest {

    private static LlmClient answering(Supplier<LlmTurn> turn) {
        return new LlmClient() {
            @Override
            public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                throw new UnsupportedOperationException();
            }

            @Override
            public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                return turn.get();
            }
        };
    }

    private static LlmTurn toolTurn(Map<String, Object> input) {
        return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("t1", "classify_reply", input)), 300, 40,
                "tool_calls");
    }

    @Test
    void returnsTheCorrectionFromTheToolCall() {
        var detector = new CorrectionDetector(answering(() -> toolTurn(
                Map.of("is_correction", true, "correction", " It is 30 days since November. "))));
        var result = detector.check("q", "21 days", "that's wrong, it's 30 days");
        assertThat(result.correction()).isEqualTo("It is 30 days since November.");
        assertThat(result.inputTokens()).isEqualTo(300);
        assertThat(result.outputTokens()).isEqualTo(40);
    }

    @Test
    void notACorrectionWhenTheToolSaysSo() {
        var detector = new CorrectionDetector(answering(() -> toolTurn(
                Map.of("is_correction", false, "correction", ""))));
        var result = detector.check("q", "a", "thanks");
        assertThat(result).isNotNull();
        assertThat(result.correction()).isNull();
    }

    @Test
    void noToolCallMeansNotACorrection() {
        // tool_choice is "auto", so the model may answer with text instead of calling the tool.
        var detector = new CorrectionDetector(answering(() ->
                new LlmTurn(StopReason.END_TURN, "Not a correction.", List.of(), 300, 10, "stop")));
        var result = detector.check("q", "a", "and annual plans?");
        assertThat(result).isNotNull();
        assertThat(result.correction()).isNull();
        assertThat(result.inputTokens()).isEqualTo(300);
    }

    @Test
    void aCorrectionWithoutTextIsIgnored() {
        var detector = new CorrectionDetector(answering(() -> toolTurn(
                Map.of("is_correction", true, "correction", "  "))));
        assertThat(detector.check("q", "a", "wrong").correction()).isNull();
    }

    @Test
    void aFailedCallIsNull() {
        var detector = new CorrectionDetector(answering(() -> {
            throw new LlmException("HTTP 400", "bad request", null);
        }));
        assertThat(detector.check("q", "a", "m")).isNull();
    }

    @Test
    void oneShotDoesNotForceTheToolAndSendsAStrictSchema() throws IOException {
        AtomicReference<String> sent = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            sent.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = """
                    {"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
                      "tool_calls":[{"id":"c1","type":"function","function":{"name":"classify_reply",
                      "arguments":"{\\"is_correction\\":true,\\"correction\\":\\"It is 30 days.\\"}"}}]}}],
                     "usage":{"prompt_tokens":320,"completion_tokens":30}}""".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var client = new OpenAiCompatibleLlmClient(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/", "claude-sonnet-5-5", "k");
            var result = new CorrectionDetector(client).check("q", "21 days", "that's wrong, it's 30 days");
            assertThat(result.correction()).isEqualTo("It is 30 days.");
            assertThat(result.inputTokens()).isEqualTo(320);

            JsonObject request = JsonParser.parseString(sent.get()).getAsJsonObject();
            assertThat(request.get("tool_choice").getAsString()).isEqualTo("auto");
            JsonObject function = request.getAsJsonArray("tools").get(0).getAsJsonObject()
                    .getAsJsonObject("function");
            assertThat(function.get("name").getAsString()).isEqualTo("classify_reply");
            assertThat(function.get("strict").getAsBoolean()).isTrue();
            assertThat(function.getAsJsonObject("parameters").get("additionalProperties").getAsBoolean()).isFalse();
        } finally {
            server.stop(0);
        }
    }
}
