package com.zer0.support;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** An MCP server on localhost shaped like tools0's: ask_docs, search_docs, read_document, record_feedback. */
public final class FakeMcpServer implements AutoCloseable {

    /** One tools/call: {@code identity} is the X-Zer0-Identity header, or null. */
    public record Call(String tool, JsonObject arguments, String authorization, String identity) {}

    private static final Gson GSON = new Gson();
    private final HttpServer server;
    public final List<Call> calls = new CopyOnWriteArrayList<>();
    public final List<String> methods = new CopyOnWriteArrayList<>();
    /** What a tool call returns: the result object (content, structuredContent, isError). */
    public volatile Function<Call, JsonObject> results = FakeMcpServer::docsAnswer;
    public volatile boolean eventStream;
    public volatile String sessionId;

    public FakeMcpServer() throws IOException {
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
        methods.add(method);
        if (!message.has("id")) {
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
            return;
        }
        Object result = switch (method) {
            case "initialize" -> JsonParser.parseString("""
                    {"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"tools0"}}""");
            case "tools/list" -> JsonParser.parseString(TOOLS);
            case "tools/call" -> {
                JsonObject params = message.getAsJsonObject("params");
                Call call = new Call(params.get("name").getAsString(), params.getAsJsonObject("arguments"),
                        exchange.getRequestHeaders().getFirst("Authorization"),
                        exchange.getRequestHeaders().getFirst("X-Zer0-Identity"));
                calls.add(call);
                yield results.apply(call);
            }
            default -> new JsonObject();
        };
        JsonObject reply = new JsonObject();
        reply.addProperty("jsonrpc", "2.0");
        reply.add("id", message.get("id"));
        reply.add("result", GSON.toJsonTree(result));
        String json = GSON.toJson(reply);
        byte[] body;
        if (eventStream) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            body = ("event: message\ndata: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
        } else {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            body = json.getBytes(StandardCharsets.UTF_8);
        }
        if (sessionId != null) {
            exchange.getResponseHeaders().add("Mcp-Session-Id", sessionId);
        }
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    /** tools0's ask_docs answer citing the refund policy; other tools answer with a small JSON object. */
    public static JsonObject docsAnswer(Call call) {
        JsonObject structured = switch (call.tool()) {
            case "ask_docs" -> JsonParser.parseString("""
                    {"interaction_id":41,"kind":"ANSWER","answer":"Monthly customers have *21 days* [1].",
                     "confidence":"HIGH","citations":[{"index":1,"document_id":7,"title":"Refund policy 2026",
                     "url":"https://docs.example/refund","quote":"full refund within 21 days"}],
                     "follow_ups":[],"suggested_people":[],"used_restricted":false,"cost_usd":0.05}""").getAsJsonObject();
            case "linear_create_issue" -> JsonParser.parseString("""
                    {"created":true,"identifier":"ENG-7","url":"https://linear.example/ENG-7","team":"Engineering",
                     "title":"Fix login"}""").getAsJsonObject();
            default -> JsonParser.parseString("{\"ok\":true}").getAsJsonObject();
        };
        return result(structured, false);
    }

    public static JsonObject result(JsonObject structured, boolean isError) {
        JsonObject result = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject text = new JsonObject();
        text.addProperty("type", "text");
        text.addProperty("text", GSON.toJson(structured));
        content.add(text);
        result.add("content", content);
        result.add("structuredContent", structured);
        result.addProperty("isError", isError);
        return result;
    }

    @Override
    public void close() {
        server.stop(0);
    }

    static final String TOOLS = """
            {"tools":[
             {"name":"ask_docs","description":"Answer a question from smallTech's documents.","inputSchema":{"type":"object",
              "properties":{"question":{"type":"string"},"audience":{"type":"object"},"conversation":{"type":"object"},
              "asker_slack_id":{"type":"string"}},"required":["question"]},"annotations":{"readOnlyHint":true}},
             {"name":"search_docs","description":"Keyword search.","inputSchema":{"type":"object",
              "properties":{"query":{"type":"string"},"audience":{"type":"object"},"limit":{"type":"integer"}},
              "required":["query"]},"annotations":{"readOnlyHint":true}},
             {"name":"read_document","description":"Read one document.","inputSchema":{"type":"object",
              "properties":{"document_id":{"type":"integer"},"audience":{"type":"object"}},"required":["document_id"]},"annotations":{"readOnlyHint":true}},
             {"name":"linear_create_issue","description":"Create a Linear issue.","inputSchema":{"type":"object",
              "properties":{"team":{"type":"string"},"title":{"type":"string"},"description":{"type":"string"},
              "asker_slack_id":{"type":"string"}},"required":["team","title"]},"annotations":{"readOnlyHint":false}},
             {"name":"mystery_tool","description":"No annotations at all.","inputSchema":{"type":"object",
              "properties":{"x":{"type":"string"}}}},
             {"name":"submit_correction","description":"Correction.","inputSchema":{"type":"object",
              "properties":{"interaction_id":{"type":"integer"},"correction":{"type":"string"}}}},
             {"name":"record_feedback","description":"Feedback.","inputSchema":{"type":"object",
              "properties":{"interaction_id":{"type":"integer"},"slack_user_id":{"type":"string"},
              "rating":{"type":"string"}},"required":["interaction_id","slack_user_id","rating"]}}
            ]}""";
}
