package com.zer0.support;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.slack.SlackApi;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** The Slack Web API on localhost: records every call and answers from a small model of the workspace. */
public final class FakeSlackServer implements AutoCloseable {

    public record Call(String method, JsonObject body) {}

    public static final String BOT = "UZER0";
    /** The bot_id on Zer0's own messages in {@link #threads}. */
    public static final String BOT_ID = "BZER0";
    private static final Gson GSON = new Gson();
    private final HttpServer server;
    public final List<Call> calls = new CopyOnWriteArrayList<>();
    public final Map<String, Boolean> privateChannels = new ConcurrentHashMap<>();
    public final Map<String, List<String>> members = new ConcurrentHashMap<>();
    public final Map<String, String> emails = new ConcurrentHashMap<>();
    public final Map<String, Boolean> bots = new ConcurrentHashMap<>();
    /** A user's home workspace (default T1) and guest / Slack Connect flags, as users.info reports them. */
    public final Map<String, String> teams = new ConcurrentHashMap<>();
    public final Map<String, String> flags = new ConcurrentHashMap<>();
    /** The users users.list reports, in order (each described as users.info would). */
    public final List<String> workspace = new CopyOnWriteArrayList<>();
    /** Channels where chat.postMessage fails (channel_not_found), e.g. a DM Slack refuses. */
    public final java.util.Set<String> failingChannels = ConcurrentHashMap.newKeySet();
    /** Display names users.info reports (profile.display_name and real_name); without one, only name = lower-case id. */
    public final Map<String, String> names = new ConcurrentHashMap<>();
    /** Channel names conversations.info reports; default the lower-case id (none for DM ids starting with D). */
    public final Map<String, String> channelNames = new ConcurrentHashMap<>();
    /**
     * Threads by thread ts (the parent's ts), oldest first, parent included: what conversations.replies answers.
     * chat.postMessage appends (a top-level post starts a thread of its own) and chat.update edits the text. Seed a
     * thread with {@link #thread}; a list put here directly may be immutable (it is copied on the first change).
     */
    public final Map<String, List<SlackApi.Message>> threads = new ConcurrentHashMap<>();
    /** Reactions added, as "channel/ts/name"; adding one twice answers already_reacted, as Slack does. */
    public final Set<String> reactions = ConcurrentHashMap.newKeySet();
    /**
     * Channel histories by channel id, in any order: what conversations.history answers (top-level messages newer
     * than {@code oldest}, newest first, {@link #historyPageSize} per page with a cursor).
     */
    public final Map<String, List<SlackApi.HistoryMessage>> history = new ConcurrentHashMap<>();
    /** Messages per conversations.history page (Slack's limit applies too when smaller). */
    public volatile int historyPageSize = 200;
    /** Methods that answer {"ok":false,"error":<code>} (e.g. conversations.replies → "ratelimited"). */
    public final Map<String, String> errors = new ConcurrentHashMap<>();
    /** The workspace URL auth.test reports ({@code url}); null leaves the field out. */
    public volatile String workspaceUrl = DEFAULT_WORKSPACE_URL;
    public static final String DEFAULT_WORKSPACE_URL = "https://smalltech-hq.slack.com/";
    /** The base of the links chat.getPermalink answers; null makes it fail (channel_not_found). */
    public volatile String permalinkBase = DEFAULT_WORKSPACE_URL;
    private final AtomicInteger ts = new AtomicInteger(1000);

    public FakeSlackServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/", exchange -> {
            String method = exchange.getRequestURI().getPath().substring("/api/".length());
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String type = exchange.getRequestHeaders().getFirst("Content-Type");
            JsonObject body = raw.isBlank() ? new JsonObject()
                    : type != null && type.startsWith("application/x-www-form-urlencoded") ? form(raw)
                    : JsonParser.parseString(raw).getAsJsonObject();
            calls.add(new Call(method, body));
            String reply = answer(method, body);
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    public String apiBase() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/";
    }

    /** Like Slack: form fields become strings; a field holding JSON text (an array or object) is parsed back. */
    private static JsonObject form(String raw) {
        JsonObject body = new JsonObject();
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String key = java.net.URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String value = eq < 0 ? "" : java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            if (value.startsWith("[") || value.startsWith("{")) {
                body.add(key, JsonParser.parseString(value));
            } else {
                body.addProperty(key, value);
            }
        }
        return body;
    }

    /** Seeds (replaces) a thread: {@code messages} oldest first, the parent first. */
    public void thread(String threadTs, SlackApi.Message... messages) {
        threads.put(threadTs, new CopyOnWriteArrayList<>(List.of(messages)));
    }

    /** The thread's messages, oldest first (empty when unknown). */
    public List<SlackApi.Message> thread(String threadTs) {
        return List.copyOf(threads.getOrDefault(threadTs, List.of()));
    }

    /** Forgets calls, threads, reactions and scripted errors (users, channels and names stay). */
    public void reset() {
        calls.clear();
        threads.clear();
        reactions.clear();
        errors.clear();
        history.clear();
        historyPageSize = 200;
        workspaceUrl = DEFAULT_WORKSPACE_URL;
        permalinkBase = DEFAULT_WORKSPACE_URL;
    }

    private static String text(JsonObject body, String field) {
        return body.has(field) && body.get(field).isJsonPrimitive() ? body.get(field).getAsString() : null;
    }

    private void append(String threadTs, SlackApi.Message m) {
        threads.compute(threadTs, (k, list) -> {
            List<SlackApi.Message> next = list instanceof CopyOnWriteArrayList<SlackApi.Message> cow ? cow
                    : new CopyOnWriteArrayList<>(list == null ? List.of() : list);
            next.add(m);
            return next;
        });
    }

    private void edit(String messageTs, String text) {
        threads.replaceAll((k, list) -> {
            if (list.stream().noneMatch(m -> messageTs.equals(m.ts()))) {
                return list;
            }
            List<SlackApi.Message> next = new CopyOnWriteArrayList<>();
            for (SlackApi.Message m : list) {
                next.add(messageTs.equals(m.ts()) ? new SlackApi.Message(m.ts(), m.user(), m.botId(), text) : m);
            }
            return next;
        });
    }

    private String answer(String method, JsonObject body) {
        String error = errors.get(method);
        if (error != null) {
            return "{\"ok\":false,\"error\":" + GSON.toJson(error) + "}";
        }
        return switch (method) {
            case "auth.test" -> "{\"ok\":true,\"user_id\":\"" + BOT + "\",\"team_id\":\"T1\",\"team\":\"smallTech HQ\""
                    + (workspaceUrl == null ? "" : ",\"url\":" + GSON.toJson(workspaceUrl)) + "}";
            case "chat.getPermalink" -> permalinkBase == null ? "{\"ok\":false,\"error\":\"channel_not_found\"}"
                    : "{\"ok\":true,\"channel\":" + GSON.toJson(text(body, "channel")) + ",\"permalink\":" + GSON.toJson(
                            permalinkBase + "archives/" + text(body, "channel") + "/p"
                                    + String.valueOf(text(body, "message_ts")).replace(".", "")) + "}";
            case "conversations.open" -> "{\"ok\":true,\"channel\":{\"id\":\"D" + body.get("users").getAsString() + "\"}}";
            case "chat.postMessage" -> {
                if (failingChannels.contains(body.get("channel").getAsString())) {
                    yield "{\"ok\":false,\"error\":\"channel_not_found\"}";
                }
                String posted = ts.incrementAndGet() + ".000";
                String threadTs = text(body, "thread_ts");
                append(threadTs != null ? threadTs : posted, new SlackApi.Message(posted, BOT, BOT_ID, text(body, "text")));
                yield "{\"ok\":true,\"ts\":\"" + posted + "\"}";
            }
            case "chat.update" -> {
                String updated = text(body, "ts");
                if (updated != null) {
                    edit(updated, text(body, "text"));
                }
                yield "{\"ok\":true}";
            }
            case "chat.postEphemeral" -> "{\"ok\":true,\"message_ts\":\"" + ts.incrementAndGet() + ".000\"}";
            case "reactions.add" -> reactions.add(text(body, "channel") + "/" + text(body, "timestamp") + "/"
                    + text(body, "name")) ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"already_reacted\"}";
            case "conversations.replies" -> {
                JsonArray messages = new JsonArray();
                for (SlackApi.Message m : thread(text(body, "ts"))) {
                    JsonObject o = new JsonObject();
                    o.addProperty("ts", m.ts());
                    if (m.user() != null) {
                        o.addProperty("user", m.user());
                    }
                    if (m.botId() != null) {
                        o.addProperty("bot_id", m.botId());
                    }
                    o.addProperty("text", m.text() == null ? "" : m.text());
                    if (!m.ts().equals(text(body, "ts"))) {
                        o.addProperty("thread_ts", text(body, "ts"));
                    }
                    messages.add(o);
                }
                yield "{\"ok\":true,\"messages\":" + GSON.toJson(messages)
                        + ",\"has_more\":false,\"response_metadata\":{\"next_cursor\":\"\"}}";
            }
            case "conversations.history" -> {
                java.math.BigDecimal oldest = text(body, "oldest") == null ? null : new java.math.BigDecimal(text(body, "oldest"));
                List<SlackApi.HistoryMessage> all = history.getOrDefault(text(body, "channel"), List.of()).stream()
                        .filter(m -> oldest == null || new java.math.BigDecimal(m.ts()).compareTo(oldest) > 0)
                        .sorted(java.util.Comparator.comparing((SlackApi.HistoryMessage m) -> new java.math.BigDecimal(m.ts()))
                                .reversed())
                        .toList();
                int limit = text(body, "limit") == null ? 100 : Integer.parseInt(text(body, "limit"));
                int size = Math.max(1, Math.min(limit, historyPageSize));
                int from = text(body, "cursor") == null ? 0 : Integer.parseInt(text(body, "cursor"));
                int to = Math.min(all.size(), from + size);
                JsonArray messages = new JsonArray();
                for (SlackApi.HistoryMessage m : all.subList(Math.min(from, all.size()), to)) {
                    JsonObject o = new JsonObject();
                    o.addProperty("ts", m.ts());
                    o.addProperty("type", "message");
                    if (m.threadTs() != null) {
                        o.addProperty("thread_ts", m.threadTs());
                    }
                    if (m.user() != null) {
                        o.addProperty("user", m.user());
                    }
                    if (m.botId() != null) {
                        o.addProperty("bot_id", m.botId());
                    }
                    if (m.subtype() != null) {
                        o.addProperty("subtype", m.subtype());
                    }
                    if (m.replyCount() > 0) {
                        o.addProperty("reply_count", m.replyCount());
                    }
                    o.addProperty("text", m.text() == null ? "" : m.text());
                    messages.add(o);
                }
                String next = to < all.size() ? Integer.toString(to) : "";
                yield "{\"ok\":true,\"messages\":" + GSON.toJson(messages) + ",\"has_more\":" + !next.isEmpty()
                        + ",\"response_metadata\":{\"next_cursor\":\"" + next + "\"}}";
            }
            case "conversations.info" -> {
                String c = body.get("channel").getAsString();
                boolean isPrivate = privateChannels.getOrDefault(c, false);
                String name = channelNames.getOrDefault(c, c.startsWith("D") ? "" : c.toLowerCase());
                yield "{\"ok\":true,\"channel\":{\"id\":\"" + c + "\",\"is_private\":" + isPrivate
                        + (name.isEmpty() ? ",\"is_im\":true" : ",\"name\":" + GSON.toJson(name)) + "}}";
            }
            case "conversations.members" -> {
                List<String> m = members.getOrDefault(body.get("channel").getAsString(), List.of());
                yield "{\"ok\":true,\"members\":[" + String.join(",", m.stream().map(s -> "\"" + s + "\"").toList()) + "]}";
            }
            case "users.info" -> "{\"ok\":true,\"user\":" + user(body.get("user").getAsString()) + "}";
            case "users.list" -> "{\"ok\":true,\"members\":[" + String.join(",", workspace.stream().map(this::user).toList())
                    + "],\"response_metadata\":{\"next_cursor\":\"\"}}";
            default -> "{\"ok\":false,\"error\":\"unknown_method\"}";
        };
    }

    private String user(String u) {
        String email = emails.get(u);
        String display = names.get(u);
        String named = display == null ? "" : ",\"real_name\":" + GSON.toJson(display);
        return "{\"id\":\"" + u + "\",\"team_id\":\"" + teams.getOrDefault(u, "T1")
                + "\"," + (flags.containsKey(u) ? "\"" + flags.get(u) + "\":true," : "")
                + "\"name\":\"" + u.toLowerCase() + "\"" + named + ",\"is_bot\":"
                + bots.getOrDefault(u, u.equals(BOT)) + ",\"profile\":{\"image_72\":\"https://avatars.example/"
                + u + ".png\"" + (email == null ? "" : ",")
                + (email == null ? "" : "\"email\":\"" + email + "\"")
                + (display == null ? "" : ",\"display_name\":" + GSON.toJson(display)
                        + ",\"real_name\":" + GSON.toJson(display)) + "}}";
    }

    public List<Call> calls(String method) {
        return calls.stream().filter(c -> c.method().equals(method)).toList();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
