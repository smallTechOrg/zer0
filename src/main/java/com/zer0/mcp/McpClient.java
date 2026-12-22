package com.zer0.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A client for one MCP server over Streamable HTTP: {@code initialize}, {@code tools/list} and {@code tools/call}.
 * Accepts a plain JSON response or a server-sent-event stream, and keeps the session id a stateful server hands out.
 * Thread-safe: calls may run in parallel.
 */
public class McpClient {

    public static final String PROTOCOL_VERSION = "2025-06-18";
    public static final String IDENTITY_HEADER = "X-Zer0-Identity";
    static final Duration CALL_TIMEOUT = Duration.ofSeconds(240);
    private static final Gson GSON = new GsonBuilder().serializeNulls().create();

    /**
     * One tool as the server describes it. {@code inputSchema} is the JSON Schema object. {@code readOnly} is the
     * MCP annotation {@code readOnlyHint}: true only when the server says so (the MCP default is "not read-only").
     */
    public record Tool(String name, String description, JsonObject inputSchema, boolean readOnly) {}

    /**
     * A tool's result. {@code structured} is {@code structuredContent} when the server sent it, otherwise the text
     * parsed as JSON when it is a JSON object, otherwise null. {@code text} joins every text content item.
     */
    public record Result(boolean isError, String text, JsonObject structured) {}

    /** Calling the server failed (network, HTTP status, JSON-RPC error). The message never holds the token. */
    public static class McpException extends RuntimeException {
        public McpException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final String name;
    private final URI url;
    private final String token;
    private final HttpClient http;
    private final AtomicLong ids = new AtomicLong();
    private volatile boolean initialized;
    private volatile String sessionId;
    private volatile String protocolVersion = PROTOCOL_VERSION;

    public McpClient(String name, String url, String token) {
        this(name, url, token, HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(15)).build());
    }

    McpClient(String name, String url, String token, HttpClient http) {
        this.name = name;
        this.url = URI.create(url);
        this.token = token;
        this.http = http;
    }

    public String name() {
        return name;
    }

    public List<Tool> listTools() {
        ensureInitialized();
        List<Tool> tools = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < 20; page++) {
            JsonObject params = new JsonObject();
            if (cursor != null) {
                params.addProperty("cursor", cursor);
            }
            JsonObject result = request("tools/list", params);
            if (result.get("tools") instanceof JsonArray array) {
                for (JsonElement e : array) {
                    if (e instanceof JsonObject t && t.get("name") != null) {
                        tools.add(new Tool(t.get("name").getAsString(),
                                t.get("description") != null && t.get("description").isJsonPrimitive()
                                        ? t.get("description").getAsString() : "",
                                t.get("inputSchema") instanceof JsonObject s ? s : new JsonObject(),
                                t.get("annotations") instanceof JsonObject a && a.get("readOnlyHint") != null
                                        && a.get("readOnlyHint").isJsonPrimitive()
                                        && a.get("readOnlyHint").getAsJsonPrimitive().isBoolean()
                                        && a.get("readOnlyHint").getAsBoolean()));
                    }
                }
            }
            cursor = result.get("nextCursor") != null && result.get("nextCursor").isJsonPrimitive()
                    ? result.get("nextCursor").getAsString() : null;
            if (cursor == null || cursor.isEmpty()) {
                break;
            }
        }
        return tools;
    }

    public Result callTool(String tool, JsonObject arguments) {
        return callTool(tool, arguments, null);
    }

    /**
     * Calls a tool. {@code identity}, when given, is sent as {@code X-Zer0-Identity} next to the bearer token: the
     * signed token saying who is asking (identity contract, section A). It is never logged.
     */
    public Result callTool(String tool, JsonObject arguments, String identity) {
        ensureInitialized();
        JsonObject params = new JsonObject();
        params.addProperty("name", tool);
        params.add("arguments", arguments == null ? new JsonObject() : arguments);
        JsonObject result = request("tools/call", params, identity);
        boolean isError = result.get("isError") != null && result.get("isError").isJsonPrimitive()
                && result.get("isError").getAsBoolean();
        StringBuilder text = new StringBuilder();
        if (result.get("content") instanceof JsonArray content) {
            for (JsonElement e : content) {
                if (e instanceof JsonObject c && "text".equals(string(c, "type")) && string(c, "text") != null) {
                    if (!text.isEmpty()) {
                        text.append('\n');
                    }
                    text.append(string(c, "text"));
                }
            }
        }
        JsonObject structured = result.get("structuredContent") instanceof JsonObject s ? s : null;
        if (structured == null && !isError) {
            try {
                JsonElement parsed = JsonParser.parseString(text.toString());
                structured = parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
            } catch (RuntimeException ignored) {
                // plain text result
            }
        }
        return new Result(isError, text.toString(), structured);
    }

    private synchronized void ensureInitialized() {
        if (initialized) {
            return;
        }
        JsonObject params = new JsonObject();
        params.addProperty("protocolVersion", PROTOCOL_VERSION);
        params.add("capabilities", new JsonObject());
        JsonObject info = new JsonObject();
        info.addProperty("name", "zer0");
        info.addProperty("version", "0.1");
        params.add("clientInfo", info);
        JsonObject result = request("initialize", params);
        if (string(result, "protocolVersion") != null) {
            protocolVersion = string(result, "protocolVersion");
        }
        notifyInitialized();
        initialized = true;
    }

    private void notifyInitialized() {
        JsonObject message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.addProperty("method", "notifications/initialized");
        try {
            http.send(builder().POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(message))).build(),
                    HttpResponse.BodyHandlers.discarding());
        } catch (IOException e) {
            throw new McpException(name + ": could not reach the MCP server (" + e.getClass().getSimpleName() + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException(name + ": interrupted", e);
        }
    }

    private HttpRequest.Builder builder() {
        return builder(null);
    }

    private HttpRequest.Builder builder(String identity) {
        HttpRequest.Builder b = HttpRequest.newBuilder(url)
                .timeout(CALL_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", protocolVersion);
        if (token != null && !token.isBlank()) {
            b.header("Authorization", "Bearer " + token.strip());
        }
        if (sessionId != null) {
            b.header("Mcp-Session-Id", sessionId);
        }
        if (identity != null && !identity.isBlank()) {
            b.header(IDENTITY_HEADER, identity);
        }
        return b;
    }

    /** One JSON-RPC request; returns its {@code result} or throws. A lost session is re-initialised once. */
    private JsonObject request(String method, JsonObject params) {
        return request(method, params, null);
    }

    private JsonObject request(String method, JsonObject params, String identity) {
        try {
            return send(method, params, identity);
        } catch (SessionExpired e) {
            synchronized (this) {
                initialized = false;
                sessionId = null;
            }
            if ("initialize".equals(method)) {
                throw new McpException(name + ": the server rejected the session", e);
            }
            ensureInitialized();
            return send(method, params, identity);
        }
    }

    private static final class SessionExpired extends RuntimeException {
        SessionExpired() {
            super("session expired");
        }
    }

    private JsonObject send(String method, JsonObject params, String identity) {
        long id = ids.incrementAndGet();
        JsonObject message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.addProperty("id", id);
        message.addProperty("method", method);
        message.add("params", params);
        HttpResponse<String> response;
        try {
            response = http.send(builder(identity).POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(message),
                    StandardCharsets.UTF_8)).build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new McpException(name + ": could not reach the MCP server (" + e.getClass().getSimpleName() + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException(name + ": interrupted", e);
        }
        if (response.statusCode() == 404 && sessionId != null) {
            throw new SessionExpired();
        }
        response.headers().firstValue("Mcp-Session-Id").ifPresent(s -> sessionId = s);
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw new McpException(name + ": the MCP server refused Zer0's token (HTTP " + response.statusCode() + ")", null);
        }
        if (response.statusCode() / 100 != 2) {
            throw new McpException(name + ": the MCP server answered HTTP " + response.statusCode(), null);
        }
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        JsonObject reply = contentType.startsWith("text/event-stream")
                ? fromEventStream(response.body(), id) : parse(response.body());
        if (reply == null) {
            throw new McpException(name + ": no response to " + method, null);
        }
        if (reply.get("error") instanceof JsonObject error) {
            throw new McpException(name + ": " + method + " failed: " + string(error, "message"), null);
        }
        return reply.get("result") instanceof JsonObject r ? r : new JsonObject();
    }

    /** The JSON-RPC response with this id among the {@code data:} lines of an event stream. */
    static JsonObject fromEventStream(String body, long id) {
        StringBuilder data = new StringBuilder();
        for (String line : (body + "\n\n").split("\n", -1)) {
            String l = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
            if (l.startsWith("data:")) {
                data.append(l.substring(5).stripLeading()).append('\n');
            } else if (l.isEmpty() && !data.isEmpty()) {
                JsonObject event = parse(data.toString());
                data.setLength(0);
                if (event != null && event.get("id") != null && event.get("id").isJsonPrimitive()
                        && event.get("id").getAsString().equals(String.valueOf(id))) {
                    return event;
                }
            }
        }
        return null;
    }

    private static JsonObject parse(String body) {
        try {
            JsonElement e = JsonParser.parseString(body);
            return e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String string(JsonObject o, String field) {
        JsonElement e = o.get(field);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }
}
