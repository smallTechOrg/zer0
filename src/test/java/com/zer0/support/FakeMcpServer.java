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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * An MCP server on localhost shaped like tools0's. By default it offers the small set the older tests know (ask_docs,
 * search_docs, read_document, linear_create_issue, an unannotated mystery_tool and the code-only tools). With
 * {@link #actionTools} it offers what tools0 offers for Phase 7 (spec/roadmap.md › Phase 7): its existing read and
 * write tools plus the ones still missing in tools0 (open_google_file, comment_google_doc, linear_update_issue,
 * linear_comment, trello_update_card, trello_comment), each with its readOnlyHint. {@link #omitted} leaves tools out
 * of tools/list, e.g. open_google_file to play "tools0 has not shipped it yet". Every tools/call is recorded.
 */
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
    /** Offer tools0's Phase 7 tool set ({@link #ACTION_TOOLS}) instead of the small default set. */
    public volatile boolean actionTools;
    /** Tool names left out of tools/list (e.g. "open_google_file"); calls to them still answer. */
    public final Set<String> omitted = ConcurrentHashMap.newKeySet();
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
            case "tools/list" -> toolList();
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

    /** The tools/list result: the default or the Phase 7 set, without the omitted tools. */
    private JsonObject toolList() {
        JsonObject list = JsonParser.parseString(actionTools ? ACTION_TOOLS : TOOLS).getAsJsonObject();
        JsonArray kept = new JsonArray();
        for (var tool : list.getAsJsonArray("tools")) {
            if (!omitted.contains(tool.getAsJsonObject().get("name").getAsString())) {
                kept.add(tool);
            }
        }
        list.add("tools", kept);
        return list;
    }

    /** Leaves {@code open_google_file} out of tools/list (true) or offers it again (false). */
    public void withoutOpenGoogleFile(boolean without) {
        if (without) {
            omitted.add("open_google_file");
        } else {
            omitted.remove("open_google_file");
        }
    }

    /** The tools only the Phase 7 set has; {@link #docsAnswer} answers them like {@link #actionsAnswer}. */
    static final Set<String> PHASE7_TOOLS = Set.of("open_google_file", "comment_google_doc", "linear_update_issue",
            "linear_comment", "trello_update_card", "trello_comment", "linear_list_teams", "trello_list_boards",
            "trello_create_card", "drive_create_file", "drive_copy_file", "drive_move_file");

    /** tools0's ask_docs answer citing the refund policy; other tools answer with a small JSON object. */
    public static JsonObject docsAnswer(Call call) {
        if (PHASE7_TOOLS.contains(call.tool())) {
            return actionsAnswer(call);
        }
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

    /** The Pricing 2027 Google Doc of the fake world: its Docs URL and what it says. */
    public static final String PRICING_DOC_ID = "1PricingDoc2027aBcDeFgHiJkLmNoP";
    public static final String PRICING_DOC_URL = "https://docs.google.com/document/d/" + PRICING_DOC_ID + "/edit";
    public static final String PRICING_TEXT = "Pricing 2027. Starter costs $29 per month and Team costs $99 per month. "
            + "Annual plans get two months free. Enterprise pricing is on request.";

    /**
     * A small consistent world behind tools0's Phase 7 tools, shaped like tools0's results (spec/roadmap.md › Phase 7
     * and tools0's spec/mcp.md › Tools): the Pricing 2027 doc, teams Engineering and smallTech, boards Sales and Ops,
     * and writes that succeed with links built from their arguments.
     */
    public static JsonObject actionsAnswer(Call call) {
        JsonObject a = call.arguments() == null ? new JsonObject() : call.arguments();
        JsonObject s = new JsonObject();
        switch (call.tool()) {
            case "open_google_file" -> {
                String url = str(a, "url", PRICING_DOC_URL);
                if (!url.contains("google.com")) {
                    s.addProperty("error", "unsupported");
                    return result(s, true);
                }
                s.addProperty("title", "Pricing 2027");
                s.addProperty("url", url);
                s.addProperty("mime_type", "application/vnd.google-apps.document");
                s.addProperty("kind", "doc");
                s.addProperty("modified_time", "2026-12-01T10:00:00Z");
                s.addProperty("owner_email", "sai@smalltech.in");
                s.addProperty("text", PRICING_TEXT);
                s.addProperty("truncated", false);
            }
            case "ask_docs" -> {
                s = JsonParser.parseString("""
                        {"interaction_id":42,"kind":"ANSWER",
                         "answer":"Starter is *$29/month*, Team *$99/month*; annual plans get two months free [1].",
                         "confidence":"HIGH","citations":[{"index":1,"document_id":12,"title":"Pricing 2027",
                         "url":"%s","quote":"Starter costs $29 per month and Team costs $99 per month."}],
                         "follow_ups":[],"suggested_people":[],"used_restricted":false,"cost_usd":0.01}"""
                        .formatted(PRICING_DOC_URL)).getAsJsonObject();
            }
            case "search_docs" -> s = JsonParser.parseString("""
                    {"hits":[{"document_id":12,"title":"Pricing 2027","source":"google_drive","url":"%s",
                     "owner":"sai@smalltech.in","modified_at":"2026-12-01T10:00:00Z",
                     "snippet":"Starter costs $29 per month and Team costs $99 per month."}],
                     "total":1,"truncated":false,"broadened":false}""".formatted(PRICING_DOC_URL)).getAsJsonObject();
            case "read_document" -> {
                s.addProperty("document_id", 12);
                s.addProperty("title", "Pricing 2027");
                s.addProperty("source", "google_drive");
                s.addProperty("url", PRICING_DOC_URL);
                s.addProperty("text", PRICING_TEXT);
                s.addProperty("truncated", false);
            }
            case "comment_google_doc" -> {
                String url = str(a, "url", PRICING_DOC_URL);
                s.addProperty("url", url.replaceAll("[?#].*$", "") + "?disco=AAAAc0mm3nt1");
                s.addProperty("comment_id", "AAAAc0mm3nt1");
                s.addProperty("title", "Pricing 2027");
            }
            case "linear_list_teams" -> s = JsonParser.parseString("""
                    {"teams":[{"id":"team-eng","key":"ENG","name":"Engineering"},
                     {"id":"team-sma","key":"SMA","name":"smallTech"}]}""").getAsJsonObject();
            case "linear_create_issue" -> {
                s.addProperty("created", true);
                s.addProperty("identifier", "ENG-301");
                s.addProperty("url", "https://linear.app/smalltech/issue/ENG-301");
                s.addProperty("team", str(a, "team", "Engineering"));
                s.addProperty("title", str(a, "title", "Untitled"));
            }
            case "linear_update_issue", "linear_comment" -> {
                String issue = str(a, "issue", "ENG-301");
                s.addProperty("identifier", issue);
                s.addProperty("url", "https://linear.app/smalltech/issue/" + issue);
                if (call.tool().equals("linear_update_issue")) {
                    s.addProperty("title", "Fix login");
                }
            }
            case "trello_list_boards" -> s = JsonParser.parseString("""
                    {"boards":[{"id":"board-sales","name":"Sales","lists":[{"id":"l-todo","name":"To do"},
                     {"id":"l-doing","name":"Doing"},{"id":"l-done","name":"Done"}]},
                     {"id":"board-ops","name":"Ops","lists":[{"id":"l-ops","name":"Backlog"}]}]}""").getAsJsonObject();
            case "trello_create_card" -> {
                s.addProperty("created", true);
                s.addProperty("url", "https://trello.com/c/Card301");
                s.addProperty("board", str(a, "board", "Sales"));
                s.addProperty("list", str(a, "list", "To do"));
                s.addProperty("title", str(a, "title", "Untitled"));
            }
            case "trello_update_card", "trello_comment" -> {
                s.addProperty("title", "Call Acme");
                s.addProperty("url", "https://trello.com/c/Card301");
            }
            case "drive_create_file", "drive_copy_file", "drive_move_file" -> {
                String source = str(a, "file_id", "new");
                String id = switch (call.tool()) {
                    case "drive_create_file" -> "1NewDoc" + Math.abs(str(a, "name", "doc").hashCode());
                    case "drive_copy_file" -> "copy-" + source;
                    default -> source;
                };
                s.addProperty("file_id", id);
                s.addProperty("name", str(a, "name", call.tool().equals("drive_copy_file") ? "Copy of " + source : "Doc"));
                s.addProperty("mime_type", "application/vnd.google-apps.document");
                s.addProperty("web_view_link", "https://docs.google.com/document/d/" + id + "/edit");
                JsonArray parents = new JsonArray();
                parents.add(str(a, "folder_id", "root"));
                s.add("parent_ids", parents);
                s.addProperty("index", "sync_requested");
            }
            default -> s.addProperty("ok", true);
        }
        return result(s, false);
    }

    private static String str(JsonObject o, String field, String fallback) {
        return o.has(field) && o.get(field).isJsonPrimitive() && !o.get(field).getAsString().isBlank()
                ? o.get(field).getAsString() : fallback;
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

    private static final String READ = "\"annotations\":{\"readOnlyHint\":true}";
    private static final String WRITE =
            "\"annotations\":{\"readOnlyHint\":false,\"destructiveHint\":false,\"idempotentHint\":false}";

    /**
     * tools0's tools in Phase 7: the ones it has today (spec/mcp.md › Tools) and the ones Zer0 still needs from it
     * (spec/roadmap.md › Phase 7 › Cross-repo dependencies). Write tools take the injected {@code asker_slack_id}.
     */
    static final String ACTION_TOOLS = """
            {"tools":[
             {"name":"ask_docs","description":"Answer a question from smallTech's documents.","inputSchema":{"type":"object",
              "properties":{"question":{"type":"string"},"audience":{"type":"object"},"conversation":{"type":"object"},
              "asker_slack_id":{"type":"string"}},"required":["question"]},%1$s},
             {"name":"search_docs","description":"Keyword search over smallTech's indexed documents.","inputSchema":{"type":"object",
              "properties":{"query":{"type":"string"},"audience":{"type":"object"},"limit":{"type":"integer"}},
              "required":["query"]},%1$s},
             {"name":"read_document","description":"Read one indexed document by its document_id.","inputSchema":{"type":"object",
              "properties":{"document_id":{"type":"integer"},"audience":{"type":"object"},"max_chars":{"type":"integer"}},
              "required":["document_id"]},%1$s},
             {"name":"open_google_file","description":"Open a Google Doc, Sheet, Slides or Drive file by its URL, with the asker's own Google access, and return its text.","inputSchema":{"type":"object",
              "properties":{"url":{"type":"string","description":"Docs / Sheets / Slides / Drive file URL"},
              "max_chars":{"type":"integer"},"asker_slack_id":{"type":"string"}},"required":["url"]},%1$s},
             {"name":"linear_list_teams","description":"List the Linear teams.","inputSchema":{"type":"object",
              "properties":{}},%1$s},
             {"name":"trello_list_boards","description":"List the Trello boards and their lists.","inputSchema":{"type":"object",
              "properties":{}},%1$s},
             {"name":"linear_create_issue","description":"Create a Linear issue.","inputSchema":{"type":"object",
              "properties":{"team":{"type":"string","description":"team id, key or name"},"title":{"type":"string"},
              "description":{"type":"string"},"priority":{"type":"string","enum":["urgent","high","medium","low"]},
              "asker_slack_id":{"type":"string"}},"required":["team","title"]},%2$s},
             {"name":"linear_update_issue","description":"Update a Linear issue: state, assignee, priority, labels, due date.","inputSchema":{"type":"object",
              "properties":{"issue":{"type":"string","description":"e.g. SMA-12"},"state":{"type":"string"},
              "assignee_email":{"type":"string"},"priority":{"type":"integer","minimum":0,"maximum":4},
              "labels_add":{"type":"array","items":{"type":"string"}},"due_date":{"type":"string","description":"YYYY-MM-DD"},
              "asker_slack_id":{"type":"string"}},"required":["issue"]},%2$s},
             {"name":"linear_comment","description":"Comment on a Linear issue.","inputSchema":{"type":"object",
              "properties":{"issue":{"type":"string"},"body":{"type":"string"},"asker_slack_id":{"type":"string"}},
              "required":["issue","body"]},%2$s},
             {"name":"trello_create_card","description":"Create a Trello card.","inputSchema":{"type":"object",
              "properties":{"board":{"type":"string","description":"board id or name"},"list":{"type":"string",
              "description":"list id or name on that board"},"title":{"type":"string"},"description":{"type":"string"},
              "asker_slack_id":{"type":"string"}},"required":["board","list","title"]},%2$s},
             {"name":"trello_update_card","description":"Update a Trello card: list, members, due date, labels.","inputSchema":{"type":"object",
              "properties":{"card":{"type":"string","description":"card URL or id"},"list":{"type":"string"},
              "members_add":{"type":"array","items":{"type":"string"}},"due":{"type":"string"},
              "labels_add":{"type":"array","items":{"type":"string"}},"asker_slack_id":{"type":"string"}},
              "required":["card"]},%2$s},
             {"name":"trello_comment","description":"Comment on a Trello card.","inputSchema":{"type":"object",
              "properties":{"card":{"type":"string"},"text":{"type":"string"},"asker_slack_id":{"type":"string"}},
              "required":["card","text"]},%2$s},
             {"name":"comment_google_doc","description":"Add a comment to a Google Doc, as the asker.","inputSchema":{"type":"object",
              "properties":{"url":{"type":"string","description":"the Google Doc URL"},"text":{"type":"string","maxLength":2000},
              "quote":{"type":"string","description":"optional: text in the doc to anchor the comment to"},
              "asker_slack_id":{"type":"string"}},"required":["url","text"]},%2$s},
             {"name":"drive_create_file","description":"Create a Google Drive file: a doc, sheet, slides or folder.","inputSchema":{"type":"object",
              "properties":{"kind":{"type":"string","enum":["doc","sheet","slides","folder"]},"name":{"type":"string"},
              "folder_id":{"type":"string"},"text":{"type":"string"},"text_format":{"type":"string","enum":["plain","markdown"]},
              "asker_slack_id":{"type":"string"}},"required":["kind","name"]},%2$s},
             {"name":"drive_copy_file","description":"Copy (clone, duplicate) a Google Drive file by its Drive id.","inputSchema":{"type":"object",
              "properties":{"file_id":{"type":"string","description":"Drive file id"},"name":{"type":"string","description":"new name"},
              "folder_id":{"type":"string","description":"target folder id"},"asker_slack_id":{"type":"string"}},
              "required":["file_id"]},%2$s},
             {"name":"drive_move_file","description":"Move a Google Drive file to another folder.","inputSchema":{"type":"object",
              "properties":{"file_id":{"type":"string"},"folder_id":{"type":"string"},"asker_slack_id":{"type":"string"}},
              "required":["file_id","folder_id"]},%2$s},
             {"name":"submit_correction","description":"Correction.","inputSchema":{"type":"object",
              "properties":{"interaction_id":{"type":"integer"},"correction":{"type":"string"}}}},
             {"name":"record_feedback","description":"Feedback.","inputSchema":{"type":"object",
              "properties":{"interaction_id":{"type":"integer"},"slack_user_id":{"type":"string"},
              "rating":{"type":"string"}},"required":["interaction_id","slack_user_id","rating"]}}
            ]}""".formatted(READ, WRITE);
}
