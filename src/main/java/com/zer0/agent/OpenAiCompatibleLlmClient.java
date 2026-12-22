package com.zer0.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Any OpenAI-compatible Chat Completions endpoint (OpenAI, OpenRouter, Groq, Together, vLLM, Ollama, LiteLLM, ...),
 * with function calling for the agent's tools. Plain HTTP and JSON, no SDK, so any server that speaks
 * {@code POST {baseUrl}/chat/completions} works.
 */
public class OpenAiCompatibleLlmClient implements LlmClient {

    static final int MAX_TOKENS = 16000;
    static final int ONE_SHOT_MAX_TOKENS = 1000;
    static final Duration TIMEOUT = Duration.ofSeconds(180);
    private static final Gson GSON = new Gson();

    private final String endpoint;
    private final String model;
    private final String apiKey;
    private final HttpClient http;

    public OpenAiCompatibleLlmClient(String baseUrl, String model, String apiKey) {
        this(baseUrl, model, apiKey, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build());
    }

    OpenAiCompatibleLlmClient(String baseUrl, String model, String apiKey, HttpClient http) {
        String base = baseUrl == null ? "" : baseUrl.strip();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        this.endpoint = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
        this.model = model;
        this.apiKey = apiKey;
        this.http = http;
    }

    @Override
    public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
        return new Session(systemPrompt, tools);
    }

    @Override
    public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
        return oneShot(model, systemPrompt, userText, tool);
    }

    /** One small call on {@code model} (this client's own model when null or blank). */
    @Override
    public LlmTurn oneShot(String model, String systemPrompt, String userText, ToolSpec tool) {
        JsonArray messages = new JsonArray();
        messages.add(message("system", systemPrompt));
        messages.add(message("user", userText));
        JsonObject body = request(pick(model), messages, List.of(tool), ONE_SHOT_MAX_TOKENS);
        // Not a forced call: Claude Sonnet/Opus 5.5 reject tool_choice "required" or a named function with HTTP 400.
        // The system prompt asks for the tool; the caller treats "no tool call" as its default answer.
        body.addProperty("tool_choice", "auto");
        return toTurn(call(body)).turn();
    }

    private String pick(String requested) {
        return requested == null || requested.isBlank() ? model : requested.strip();
    }

    @Override
    public String activeModel() {
        return model;
    }

    JsonObject request(String model, JsonArray messages, List<ToolSpec> tools, int maxTokens) {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("max_tokens", maxTokens);
        body.add("messages", messages);
        if (!tools.isEmpty()) {
            JsonArray array = new JsonArray();
            tools.forEach(t -> array.add(toTool(t)));
            body.add("tools", array);
        }
        return body;
    }

    static JsonObject toTool(ToolSpec spec) {
        JsonObject parameters = new JsonObject();
        parameters.addProperty("type", "object");
        parameters.add("properties", GSON.toJsonTree(spec.properties()));
        parameters.add("required", GSON.toJsonTree(spec.required()));
        if (spec.strict()) {
            parameters.addProperty("additionalProperties", false);
        }
        JsonObject function = new JsonObject();
        function.addProperty("name", spec.name());
        function.addProperty("description", spec.description());
        function.add("parameters", parameters);
        if (spec.strict()) {
            function.addProperty("strict", true);
        }
        JsonObject tool = new JsonObject();
        tool.addProperty("type", "function");
        tool.add("function", function);
        return tool;
    }

    private static JsonObject message(String role, String content) {
        JsonObject m = new JsonObject();
        m.addProperty("role", role);
        m.addProperty("content", content);
        return m;
    }

    /** The response body, or an {@link LlmException} naming what went wrong (never the key). */
    JsonObject call(JsonObject body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body), StandardCharsets.UTF_8));
        if (apiKey != null && !apiKey.isBlank()) {
            request.header("Authorization", "Bearer " + apiKey.strip());
        }
        HttpResponse<String> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new LlmException(e.getClass().getSimpleName() + " (network)", e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("interrupted", "interrupted", e);
        } catch (IllegalArgumentException e) {
            throw new LlmException("bad_url", "the base URL is not valid: " + e.getMessage(), e);
        }
        JsonObject parsed;
        try {
            JsonElement element = JsonParser.parseString(response.body());
            parsed = element.isJsonObject() ? element.getAsJsonObject() : new JsonObject();
        } catch (RuntimeException e) {
            parsed = new JsonObject();
        }
        if (response.statusCode() / 100 != 2) {
            String type = "HTTP " + response.statusCode();
            String message = "the endpoint answered HTTP " + response.statusCode();
            if (parsed.get("error") instanceof JsonObject error) {
                String code = string(error, "type");
                if (code == null) {
                    code = string(error, "code");
                }
                if (code != null) {
                    type = code + ", " + type;
                }
                if (string(error, "message") != null) {
                    message = string(error, "message");
                }
            }
            throw new LlmException("OpenAiCompatible (" + type + ")", message, null);
        }
        return parsed;
    }

    record Parsed(LlmTurn turn, JsonObject assistantMessage) {}

    static Parsed toTurn(JsonObject response) {
        JsonArray choices = response.getAsJsonArray("choices");
        if (choices == null || choices.isEmpty() || !(choices.get(0) instanceof JsonObject choice)) {
            throw new LlmException("bad_response", "the endpoint returned no choices", null);
        }
        JsonObject message = choice.get("message") instanceof JsonObject m ? m : new JsonObject();
        String text = string(message, "content");
        List<ToolCall> calls = new ArrayList<>();
        if (message.get("tool_calls") instanceof JsonArray toolCalls) {
            for (JsonElement element : toolCalls) {
                if (!(element instanceof JsonObject call) || !(call.get("function") instanceof JsonObject fn)) {
                    continue;
                }
                calls.add(new ToolCall(string(call, "id"), string(fn, "name"), arguments(fn.get("arguments"))));
            }
        }
        String finish = string(choice, "finish_reason");
        String raw = finish == null ? "none" : finish;
        StopReason stop = switch (raw) {
            case "tool_calls", "function_call" -> StopReason.TOOL_USE;
            case "stop" -> calls.isEmpty() ? StopReason.END_TURN : StopReason.TOOL_USE;
            case "length" -> StopReason.MAX_TOKENS;
            case "content_filter" -> StopReason.REFUSAL;
            default -> calls.isEmpty() ? StopReason.OTHER : StopReason.TOOL_USE;
        };
        long input = 0;
        long output = 0;
        if (response.get("usage") instanceof JsonObject usage) {
            input = number(usage, "prompt_tokens");
            output = number(usage, "completion_tokens");
        }
        // The assistant message goes back into the history as sent, minus fields some servers reject on input.
        JsonObject echo = new JsonObject();
        echo.addProperty("role", "assistant");
        echo.add("content", message.has("content") ? message.get("content") : com.google.gson.JsonNull.INSTANCE);
        if (message.has("tool_calls")) {
            echo.add("tool_calls", message.get("tool_calls"));
        }
        return new Parsed(new LlmTurn(stop, text == null ? "" : text, List.copyOf(calls), input, output, raw), echo);
    }

    /** Tool arguments arrive as a JSON string (some servers send an object). Null when they are not an object. */
    private static Map<String, Object> arguments(JsonElement arguments) {
        try {
            JsonElement element = arguments == null ? null
                    : arguments.isJsonPrimitive() ? JsonParser.parseString(arguments.getAsString()) : arguments;
            if (element == null || !element.isJsonObject()) {
                return null;
            }
            Map<String, Object> map = GSON.fromJson(element, new TypeToken<LinkedHashMap<String, Object>>() {}.getType());
            return normalise(map);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Gson reads every number as a double; whole numbers become longs so tools see 5, not 5.0. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalise(Map<String, Object> map) {
        map.replaceAll((k, v) -> normaliseValue(v));
        return map;
    }

    @SuppressWarnings("unchecked")
    private static Object normaliseValue(Object v) {
        if (v instanceof Double d && d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
            return d.longValue();
        }
        if (v instanceof Map<?, ?> m) {
            return normalise((Map<String, Object>) m);
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            l.forEach(x -> out.add(normaliseValue(x)));
            return out;
        }
        return v;
    }

    private static String string(JsonObject o, String field) {
        JsonElement e = o.get(field);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    private static long number(JsonObject o, String field) {
        JsonElement e = o.get(field);
        try {
            return e != null && e.isJsonPrimitive() ? e.getAsLong() : 0;
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private final class Session implements LlmSession {

        private final List<ToolSpec> tools;
        private final JsonArray messages = new JsonArray();
        private volatile String sessionModel = model;

        Session(String systemPrompt, List<ToolSpec> tools) {
            this.tools = tools;
            messages.add(message("system", systemPrompt));
        }

        @Override
        public LlmTurn send(String userText) {
            messages.add(message("user", userText));
            return next();
        }

        @Override
        public LlmTurn sendToolResults(List<ToolResult> results, String note) {
            for (ToolResult result : results) {
                JsonObject m = new JsonObject();
                m.addProperty("role", "tool");
                m.addProperty("tool_call_id", result.toolUseId());
                m.addProperty("content", result.isError() ? "Error: " + result.content() : result.content());
                messages.add(m);
            }
            if (note != null) {
                messages.add(message("user", note));
            }
            return next();
        }

        @Override
        public void useModel(String model) {
            sessionModel = pick(model);
        }

        private LlmTurn next() {
            Parsed parsed = toTurn(call(request(sessionModel, messages, tools, MAX_TOKENS)));
            messages.add(parsed.assistantMessage());
            return parsed.turn();
        }
    }
}
