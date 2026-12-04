package com.zer0.support;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** The Slack Web API on localhost: records every call and answers from a small model of the workspace. */
public final class FakeSlackServer implements AutoCloseable {

    public record Call(String method, JsonObject body) {}

    public static final String BOT = "UZER0";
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

    private String answer(String method, JsonObject body) {
        return switch (method) {
            case "auth.test" -> "{\"ok\":true,\"user_id\":\"" + BOT + "\",\"team_id\":\"T1\",\"team\":\"smallTech HQ\"}";
            case "chat.postMessage" -> failingChannels.contains(body.get("channel").getAsString())
                    ? "{\"ok\":false,\"error\":\"channel_not_found\"}"
                    : "{\"ok\":true,\"ts\":\"" + ts.incrementAndGet() + ".000\"}";
            case "conversations.open" -> "{\"ok\":true,\"channel\":{\"id\":\"D" + body.get("users").getAsString() + "\"}}";
            case "chat.update", "chat.postEphemeral" -> "{\"ok\":true}";
            case "conversations.info" -> {
                String c = body.get("channel").getAsString();
                boolean isPrivate = privateChannels.getOrDefault(c, false);
                yield "{\"ok\":true,\"channel\":{\"id\":\"" + c + "\",\"is_private\":" + isPrivate + "}}";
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
        return "{\"id\":\"" + u + "\",\"team_id\":\"" + teams.getOrDefault(u, "T1")
                + "\"," + (flags.containsKey(u) ? "\"" + flags.get(u) + "\":true," : "")
                + "\"name\":\"" + u.toLowerCase() + "\",\"is_bot\":"
                + bots.getOrDefault(u, u.equals(BOT)) + ",\"profile\":{\"image_72\":\"https://avatars.example/"
                + u + ".png\"" + (email == null ? "" : ",")
                + (email == null ? "" : "\"email\":\"" + email + "\"") + "}}";
    }

    public List<Call> calls(String method) {
        return calls.stream().filter(c -> c.method().equals(method)).toList();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
