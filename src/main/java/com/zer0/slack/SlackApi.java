package com.zer0.slack;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.config.Zer0Properties;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** The Slack Web API methods Zer0 uses, over plain HTTP with the bot token. Retries rate limits a few times. */
@Component
public class SlackApi {

    static final int MAX_RETRIES = 3;
    static final long MAX_RETRY_AFTER_SECONDS = 20;
    private static final Gson GSON = new Gson();
    /**
     * Methods that accept a JSON body. Slack's read methods (users.info, conversations.info, conversations.members,
     * auth.test, ...) ignore JSON bodies, so a JSON {"user": ...} reads as a missing argument (users.info then answers
     * user_not_found). Every other method is sent form-encoded.
     */
    static final Set<String> JSON_METHODS = Set.of("chat.postMessage", "chat.update", "chat.postEphemeral");

    /** Who can read a channel: everyone in the workspace, or only its members (private channel, DM, group DM). */
    public enum Privacy { PUBLIC, PRIVATE }

    /**
     * A Slack user as Zer0 needs them. {@code email} is null when the app may not read emails. {@code teamId} is their
     * home workspace; {@code guest} is true for guests (is_restricted, is_ultra_restricted) and Slack Connect users
     * from another organisation (is_stranger).
     */
    public record User(String id, String email, String name, boolean bot, boolean deleted, String teamId,
            boolean guest, String image) {

        public User(String id, String email, String name, boolean bot, boolean deleted) {
            this(id, email, name, bot, deleted, null, false, null);
        }
    }

    /** A Slack call that did not succeed. {@code code} is Slack's error code or a short reason; never a secret. */
    public static class SlackException extends RuntimeException {
        private final String code;

        public SlackException(String method, String code) {
            super(method + " failed: " + code);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final String base;
    private final String token;
    private final HttpClient http;
    private final java.util.function.LongConsumer sleeper;
    private volatile String botUserId;
    private volatile String workspaceUrl;

    @Autowired
    public SlackApi(Zer0Properties props) {
        this(props.slack().apiBase(), props.slack().botToken(),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(), SlackApi::sleep);
    }

    SlackApi(String base, String token, HttpClient http, java.util.function.LongConsumer sleeper) {
        this.base = base == null || base.isBlank() ? "https://slack.com/api/" : base.endsWith("/") ? base : base + "/";
        this.token = token;
        this.http = http;
        this.sleeper = sleeper;
    }

    public String postMessage(String channel, String threadTs, String text, JsonArray blocks) {
        JsonObject body = new JsonObject();
        body.addProperty("channel", channel);
        body.addProperty("text", text);
        body.addProperty("unfurl_links", false);
        body.addProperty("unfurl_media", false);
        if (threadTs != null) {
            body.addProperty("thread_ts", threadTs);
        }
        if (blocks != null && !blocks.isEmpty()) {
            body.add("blocks", blocks);
        }
        return string(call("chat.postMessage", body), "ts");
    }

    /** The bot's direct message channel with this user (conversations.open, bot scope {@code im:write}). */
    public String openDm(String userId) {
        JsonObject body = new JsonObject();
        body.addProperty("users", userId);
        JsonObject channel = call("conversations.open", body).getAsJsonObject("channel");
        String id = string(channel, "id");
        if (id == null) {
            throw new SlackException("conversations.open", "no_channel");
        }
        return id;
    }

    public void updateMessage(String channel, String ts, String text, JsonArray blocks) {
        JsonObject body = new JsonObject();
        body.addProperty("channel", channel);
        body.addProperty("ts", ts);
        body.addProperty("text", text);
        body.add("blocks", blocks == null ? new JsonArray() : blocks);
        call("chat.update", body);
    }

    public void postEphemeral(String channel, String threadTs, String user, String text) {
        JsonObject body = new JsonObject();
        body.addProperty("channel", channel);
        body.addProperty("user", user);
        body.addProperty("text", text);
        if (threadTs != null) {
            body.addProperty("thread_ts", threadTs);
        }
        call("chat.postEphemeral", body);
    }

    /** A message as conversations.replies reports it. {@code user} or {@code botId} may be null. */
    public record Message(String ts, String user, String botId, String text) {}

    /**
     * The newest {@code newest} messages of a thread (all of them when {@code newest <= 0}), oldest first, the parent
     * included. Throws {@link SlackException} when Slack refuses (the caller falls back).
     */
    public List<Message> threadReplies(String channel, String threadTs, int newest) {
        List<Message> messages = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < 10; page++) {
            JsonObject body = new JsonObject();
            body.addProperty("channel", channel);
            body.addProperty("ts", threadTs);
            body.addProperty("limit", 200);
            if (cursor != null) {
                body.addProperty("cursor", cursor);
            }
            JsonObject response = call("conversations.replies", body);
            if (response.get("messages") instanceof JsonArray array) {
                for (JsonElement e : array) {
                    if (e instanceof JsonObject m && string(m, "ts") != null) {
                        messages.add(new Message(string(m, "ts"), string(m, "user"), string(m, "bot_id"),
                                string(m, "text")));
                    }
                }
            }
            cursor = response.get("response_metadata") instanceof JsonObject meta ? string(meta, "next_cursor") : null;
            if (cursor == null || cursor.isEmpty()) {
                break;
            }
        }
        return newest > 0 && messages.size() > newest ? List.copyOf(messages.subList(messages.size() - newest,
                messages.size())) : List.copyOf(messages);
    }

    /**
     * A message as conversations.history reports it. {@code threadTs} is set on a thread parent (equal to {@code ts})
     * and on a broadcast reply; {@code replyCount} is the number of replies of a thread parent (0 otherwise).
     */
    public record HistoryMessage(String ts, String threadTs, String user, String botId, String subtype, String text,
            int replyCount) {}

    /** Most pages read by {@link #channelHistory} (200 messages each). */
    static final int MAX_HISTORY_PAGES = 50;

    /**
     * The channel's top-level messages since {@code oldestTs} (exclusive; null = all), oldest first, paged with the
     * cursor (at most {@link #MAX_HISTORY_PAGES} pages of 200). Thread replies are not included: read them with
     * {@link #threadReplies}. Throws {@link SlackException} when Slack refuses.
     */
    public List<HistoryMessage> channelHistory(String channel, String oldestTs) {
        List<HistoryMessage> messages = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_HISTORY_PAGES; page++) {
            JsonObject body = new JsonObject();
            body.addProperty("channel", channel);
            body.addProperty("limit", 200);
            if (oldestTs != null && !oldestTs.isBlank()) {
                body.addProperty("oldest", oldestTs);
            }
            if (cursor != null) {
                body.addProperty("cursor", cursor);
            }
            JsonObject response = call("conversations.history", body);
            if (response.get("messages") instanceof JsonArray array) {
                for (JsonElement e : array) {
                    if (e instanceof JsonObject m && string(m, "ts") != null) {
                        int replies = m.get("reply_count") instanceof JsonElement r && r.isJsonPrimitive()
                                && r.getAsJsonPrimitive().isNumber() ? r.getAsInt() : 0;
                        messages.add(new HistoryMessage(string(m, "ts"), string(m, "thread_ts"), string(m, "user"),
                                string(m, "bot_id"), string(m, "subtype"), string(m, "text"), replies));
                    }
                }
            }
            cursor = response.get("response_metadata") instanceof JsonObject meta ? string(meta, "next_cursor") : null;
            if (cursor == null || cursor.isEmpty()) {
                break;
            }
        }
        // Slack answers newest first.
        messages.sort(java.util.Comparator.comparing(m -> new java.math.BigDecimal(m.ts())));
        return List.copyOf(messages);
    }

    /** Adds the reaction {@code name} (e.g. "eyes") to a message. Slack's already_reacted is not an error here. */
    public void addReaction(String channel, String ts, String name) {
        JsonObject body = new JsonObject();
        body.addProperty("channel", channel);
        body.addProperty("timestamp", ts);
        body.addProperty("name", name);
        try {
            call("reactions.add", body);
        } catch (SlackException e) {
            if (!"already_reacted".equals(e.code())) {
                throw e;
            }
        }
    }

    /** The channel's name (conversations.info), without "#"; null when unknown (a DM, or Slack refuses). */
    public String channelName(String channel) {
        JsonObject body = new JsonObject();
        body.addProperty("channel", channel);
        try {
            JsonObject info = call("conversations.info", body).getAsJsonObject("channel");
            String name = string(info, "name");
            return name == null || name.isBlank() ? null : name;
        } catch (SlackException | ClassCastException e) {
            return null;
        }
    }

    public Privacy privacy(String channel) {
        JsonObject body = new JsonObject();
        body.addProperty("channel", channel);
        JsonObject info = call("conversations.info", body).getAsJsonObject("channel");
        if (info == null) {
            throw new SlackException("conversations.info", "no_channel");
        }
        return bool(info, "is_private") || bool(info, "is_im") || bool(info, "is_mpim") ? Privacy.PRIVATE : Privacy.PUBLIC;
    }

    public Set<String> channelMembers(String channel) {
        Set<String> members = new LinkedHashSet<>();
        String cursor = null;
        for (int page = 0; page < 50; page++) {
            JsonObject body = new JsonObject();
            body.addProperty("channel", channel);
            body.addProperty("limit", 200);
            if (cursor != null) {
                body.addProperty("cursor", cursor);
            }
            JsonObject response = call("conversations.members", body);
            if (response.get("members") instanceof JsonArray array) {
                array.forEach(e -> members.add(e.getAsString()));
            }
            cursor = response.get("response_metadata") instanceof JsonObject meta ? string(meta, "next_cursor") : null;
            if (cursor == null || cursor.isEmpty()) {
                break;
            }
        }
        return members;
    }

    public User user(String userId) {
        JsonObject body = new JsonObject();
        body.addProperty("user", userId);
        JsonObject u = call("users.info", body).getAsJsonObject("user");
        if (u == null) {
            throw new SlackException("users.info", "user_not_found");
        }
        return user(u, userId);
    }

    /** Everyone users.list reports for the bot's workspace (bots, deleted users and guests included). */
    public List<User> workspaceUsers() {
        List<User> users = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < 100; page++) {
            JsonObject body = new JsonObject();
            body.addProperty("limit", 200);
            if (cursor != null) {
                body.addProperty("cursor", cursor);
            }
            JsonObject response = call("users.list", body);
            if (response.get("members") instanceof JsonArray array) {
                for (JsonElement e : array) {
                    if (e instanceof JsonObject u && string(u, "id") != null) {
                        users.add(user(u, string(u, "id")));
                    }
                }
            }
            cursor = response.get("response_metadata") instanceof JsonObject meta ? string(meta, "next_cursor") : null;
            if (cursor == null || cursor.isEmpty()) {
                break;
            }
        }
        return users;
    }

    /** A users.info / users.list user object as a {@link User}. */
    private static User user(JsonObject u, String userId) {
        JsonObject profile = u.get("profile") instanceof JsonObject p ? p : new JsonObject();
        String name = firstText(string(profile, "display_name"), string(u, "real_name"), string(profile, "real_name"),
                string(u, "name"), userId);
        return new User(userId, string(profile, "email"), name, bool(u, "is_bot") || "USLACKBOT".equals(userId),
                bool(u, "deleted"), string(u, "team_id"),
                bool(u, "is_restricted") || bool(u, "is_ultra_restricted") || bool(u, "is_stranger"),
                firstText(string(profile, "image_72"), string(profile, "image_48")));
    }

    /** The bot's own workspace id (auth.test). */
    public String botTeamId() {
        return string(call("auth.test", new JsonObject()), "team_id");
    }

    /** The name of the bot's own workspace (auth.test) when it is {@code teamId}, else null. */
    public String workspaceName(String teamId) {
        JsonObject auth = call("auth.test", new JsonObject());
        return teamId != null && teamId.equals(string(auth, "team_id")) ? string(auth, "team") : null;
    }

    /**
     * The workspace URL from auth.test ({@code url}, e.g. "https://smalltech.slack.com/", always ending in "/"), cached
     * once known; null when Slack does not say or the call fails (tried again next time).
     */
    public String workspaceUrl() {
        String url = workspaceUrl;
        if (url == null) {
            try {
                String u = string(call("auth.test", new JsonObject()), "url");
                if (u != null && u.startsWith("https://") && !u.isBlank()) {
                    url = u.endsWith("/") ? u : u + "/";
                    workspaceUrl = url;
                }
            } catch (SlackException e) {
                return null;
            }
        }
        return url;
    }

    /** A message's permalink (chat.getPermalink), or null when Slack cannot give one. */
    public String permalink(String channel, String messageTs) {
        JsonObject body = new JsonObject();
        body.addProperty("channel", channel);
        body.addProperty("message_ts", messageTs);
        try {
            String link = string(call("chat.getPermalink", body), "permalink");
            return link != null && link.startsWith("https://") ? link : null;
        } catch (SlackException e) {
            return null;
        }
    }

    public String botUserId() {
        String id = botUserId;
        if (id == null) {
            id = string(call("auth.test", new JsonObject()), "user_id");
            botUserId = id;
        }
        return id;
    }

    /** One Web API call with a JSON body. Returns the parsed response when {@code ok} is true, else throws. */
    static String contentType(String method) {
        return JSON_METHODS.contains(method) ? "application/json; charset=utf-8"
                : "application/x-www-form-urlencoded; charset=utf-8";
    }

    /** The request body: JSON for {@link #JSON_METHODS}, otherwise form fields (non-string values as JSON text). */
    static String encode(String method, JsonObject body) {
        if (JSON_METHODS.contains(method)) {
            return GSON.toJson(body);
        }
        StringBuilder form = new StringBuilder();
        for (var entry : body.entrySet()) {
            JsonElement v = entry.getValue();
            if (v == null || v.isJsonNull()) {
                continue;
            }
            String value = v.isJsonPrimitive() ? v.getAsString() : GSON.toJson(v);
            if (form.length() > 0) {
                form.append('&');
            }
            form.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        }
        return form.toString();
    }

    JsonObject call(String method, JsonObject body) {
        if (token == null || token.isBlank()) {
            throw new SlackException(method, "no_bot_token");
        }
        for (int attempt = 0; ; attempt++) {
            HttpResponse<String> response;
            try {
                response = http.send(HttpRequest.newBuilder(URI.create(base + method))
                                .timeout(Duration.ofSeconds(20))
                                .header("Authorization", "Bearer " + token)
                                .header("Content-Type", contentType(method))
                                .POST(HttpRequest.BodyPublishers.ofString(encode(method, body), StandardCharsets.UTF_8))
                                .build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new SlackException(method, "network (" + e.getClass().getSimpleName() + ")");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SlackException(method, "interrupted");
            }
            if (response.statusCode() == 429 && attempt < MAX_RETRIES) {
                long wait = response.headers().firstValue("Retry-After").map(SlackApi::seconds).orElse(2L);
                sleeper.accept(Math.min(MAX_RETRY_AFTER_SECONDS, Math.max(1, wait)));
                continue;
            }
            JsonObject parsed;
            try {
                JsonElement e = JsonParser.parseString(response.body());
                parsed = e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
            } catch (RuntimeException e) {
                parsed = new JsonObject();
            }
            if (!bool(parsed, "ok")) {
                String code = string(parsed, "error");
                throw new SlackException(method, code != null ? code : "HTTP " + response.statusCode());
            }
            return parsed;
        }
    }

    private static long seconds(String value) {
        try {
            return Long.parseLong(value.strip());
        } catch (NumberFormatException e) {
            return 2;
        }
    }

    private static void sleep(long seconds) {
        try {
            Thread.sleep(Duration.ofSeconds(seconds));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String firstText(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.strip();
            }
        }
        return null;
    }

    static String string(JsonObject o, String field) {
        JsonElement e = o == null ? null : o.get(field);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    static boolean bool(JsonObject o, String field) {
        JsonElement e = o == null ? null : o.get(field);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() && e.getAsBoolean();
    }
}
