package com.zer0.connections;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * {@link TrelloApi} over HTTPS ({@code zer0.trello.api-url}, default {@code https://api.trello.com/1}). Key and token
 * go in {@code Authorization: OAuth oauth_consumer_key="…", oauth_token="…"}. The token is a path segment of
 * {@code /tokens/{token}} (Trello has no other way to ask), so no URL is ever logged.
 */
@Component
public class HttpTrelloApi implements TrelloApi {

    private static final Logger log = LoggerFactory.getLogger(HttpTrelloApi.class);
    private static final int REASON_MAX = 80;

    private final String base;
    private final HttpClient http;

    public HttpTrelloApi(@Value("${zer0.trello.api-url:https://api.trello.com/1}") String base) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    @Override
    public Member me(String key, String token) {
        JsonObject o = call("/members/me?fields=id,username,fullName", key, token, "read_member");
        String id = str(o, "id");
        if (id == null) {
            throw new Unavailable("Trello sent an answer Zer0 could not read.");
        }
        return new Member(id, str(o, "username") == null ? id : str(o, "username"), str(o, "fullName"));
    }

    @Override
    public Optional<Instant> tokenExpiry(String key, String token) {
        JsonObject o = call("/tokens/" + token + "?fields=dateExpires", key, token, "read_token");
        String expires = str(o, "dateExpires");
        if (expires == null || expires.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Instant.parse(expires));
        } catch (DateTimeParseException e) {
            throw new Unavailable("Trello sent an answer Zer0 could not read.");
        }
    }

    private JsonObject call(String path, String key, String token, String what) {
        HttpResponse<String> r;
        try {
            r = http.send(HttpRequest.newBuilder(URI.create(base + path))
                    .header("Authorization", "OAuth oauth_consumer_key=\"" + key + "\", oauth_token=\"" + token + "\"")
                    .header("Accept", "application/json").header("User-Agent", "zer0")
                    .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException | IllegalArgumentException e) {
            log.warn("trello_call failed: {} error={}", what, e.getClass().getSimpleName());
            throw new Unavailable("Trello could not be reached. Try again.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("Trello could not be reached. Try again.");
        }
        int status = r.statusCode();
        if (status / 100 != 2) {
            log.warn("trello_call failed: {} status={}", what, status);
            if (status / 100 == 4 && status != 429 && status != 408) {
                throw new Refused(status, reason(r.body(), status, key, token));
            }
            throw new Unavailable("Trello is not answering properly (HTTP " + status + "). Try again.");
        }
        try {
            JsonElement e = JsonParser.parseString(r.body());
            return e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
        } catch (RuntimeException e) {
            throw new Unavailable("Trello sent an answer Zer0 could not read.");
        }
    }

    /**
     * Trello's short refusal text ("invalid key", "invalid token", "expired token"): the key and token removed, only
     * plain characters kept, runs of 20+ letters and digits dropped, at most 80 characters; "HTTP <status>" when nothing is left.
     */
    static String reason(String body, int status, String key, String token) {
        String s = body == null ? "" : body;
        if (key != null && !key.isEmpty()) {
            s = s.replace(key, "");
        }
        if (token != null && !token.isEmpty()) {
            s = s.replace(token, "");
        }
        // Long runs of letters and digits look like keys or tokens (or pieces of them): dropped.
        s = s.replaceAll("[A-Za-z0-9]{20,}", " ").replaceAll("[^A-Za-z0-9 .,:'_-]", " ").replaceAll("\\s+", " ")
                .strip();
        if (s.length() > REASON_MAX) {
            s = s.substring(0, REASON_MAX).strip();
        }
        return s.isEmpty() ? "HTTP " + status : s;
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : null;
    }
}
