package com.zer0.support;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A small MCP server on localhost with exactly the tools it is given (name to readOnlyHint), for tests of how Zer0
 * routes between agents (code0's and tools0's GitHub tools). Every tools/call is recorded. {@link #failCalls}: tools/call
 * answers HTTP 500 (the agent is down: Zer0's client throws McpException); {@link #failList}: tools/list answers 500.
 */
public final class FakeAgentMcp implements AutoCloseable {

    private final HttpServer server;
    private final Map<String, Boolean> tools;
    public final List<FakeMcpServer.Call> calls = new CopyOnWriteArrayList<>();
    public volatile boolean failCalls;
    public volatile boolean failList;
    /** What a tool call answers (structuredContent), by tool name; default {"ok":true}. */
    public final Map<String, JsonObject> answers = new java.util.concurrent.ConcurrentHashMap<>();

    public FakeAgentMcp(String name, Map<String, Boolean> tools) throws IOException {
        this.tools = new LinkedHashMap<>(tools);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", this::handle);
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    private void handle(HttpExchange exchange) throws IOException {
        JsonObject message = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8)).getAsJsonObject();
        String method = message.get("method").getAsString();
        if (!message.has("id")) {
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
            return;
        }
        if ((failList && method.equals("tools/list")) || (failCalls && method.equals("tools/call"))) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
            return;
        }
        JsonObject result = switch (method) {
            case "initialize" -> JsonParser.parseString("""
                    {"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"fake"}}""")
                    .getAsJsonObject();
            case "tools/list" -> list();
            case "tools/call" -> {
                JsonObject params = message.getAsJsonObject("params");
                String tool = params.get("name").getAsString();
                calls.add(new FakeMcpServer.Call(tool, params.getAsJsonObject("arguments"),
                        exchange.getRequestHeaders().getFirst("Authorization"),
                        exchange.getRequestHeaders().getFirst("X-Zer0-Identity")));
                yield FakeMcpServer.result(answers.getOrDefault(tool,
                        JsonParser.parseString("{\"ok\":true}").getAsJsonObject()), false);
            }
            default -> new JsonObject();
        };
        JsonObject reply = new JsonObject();
        reply.addProperty("jsonrpc", "2.0");
        reply.add("id", message.get("id"));
        reply.add("result", result);
        byte[] body = reply.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private JsonObject list() {
        JsonArray array = new JsonArray();
        tools.forEach((name, readOnly) -> {
            JsonObject t = new JsonObject();
            t.addProperty("name", name);
            t.addProperty("description", "Fake " + name + ".");
            t.add("inputSchema", JsonParser.parseString("""
                    {"type":"object","properties":{"repo":{"type":"string"},"request":{"type":"string"},
                     "question":{"type":"string"},"idea":{"type":"string"},"id":{"type":"string"},
                     "change_id":{"type":"string"},"plan_version":{"type":"integer"},"query":{"type":"string"}}}"""));
            JsonObject ann = new JsonObject();
            ann.addProperty("readOnlyHint", readOnly);
            t.add("annotations", ann);
            array.add(t);
        });
        JsonObject out = new JsonObject();
        out.add("tools", array);
        return out;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
