package com.zer0.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Trello's REST API on localhost under {@code /1} (SMA-219): {@code GET /1/members/me} and {@code GET
 * /1/tokens/{token}}, authenticated by {@code Authorization: OAuth oauth_consumer_key="…", oauth_token="…"}. A wrong
 * key answers 401 {@code invalid key}, a wrong token 401 {@code invalid token}, as Trello does. {@link #forceStatus}
 * makes every call fail with that status and {@link #forceBody}.
 */
public final class FakeTrello implements AutoCloseable {

    public static final String KEY = "0123456789abcdef0123456789abcdef";
    public static final String TOKEN = "ATTA" + "fedcba9876543210".repeat(4) + "C0FFEE12";
    public static final String MEMBER_ID = "5f0000000000000000000001";
    public static final String USERNAME = "smalltechbot";

    private static final Pattern AUTH = Pattern.compile(
            "OAuth oauth_consumer_key=\"([^\"]*)\", oauth_token=\"([^\"]*)\"");

    private final HttpServer server;
    public volatile String validKey = KEY;
    public volatile String validToken = TOKEN;
    /** dateExpires of the token: null = never. */
    public volatile String expires;
    public volatile int forceStatus;
    public volatile String forceBody = "";
    /** Path and query of every request (the token is in /tokens/ paths, as at Trello). */
    public final List<String> requests = new CopyOnWriteArrayList<>();
    public final AtomicInteger memberCalls = new AtomicInteger();

    public FakeTrello() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/1/members/me", ex -> handle(ex, true));
        server.createContext("/1/tokens/", ex -> handle(ex, false));
        server.start();
    }

    public String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/1";
    }

    public void reset() {
        validKey = KEY;
        validToken = TOKEN;
        expires = null;
        forceStatus = 0;
        forceBody = "";
        requests.clear();
        memberCalls.set(0);
    }

    private void handle(HttpExchange ex, boolean member) throws IOException {
        String uri = ex.getRequestURI().getRawPath()
                + (ex.getRequestURI().getRawQuery() == null ? "" : "?" + ex.getRequestURI().getRawQuery());
        requests.add(uri);
        if (member) {
            memberCalls.incrementAndGet();
        }
        if (forceStatus != 0) {
            send(ex, forceStatus, "text/plain", forceBody);
            return;
        }
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        Matcher m = auth == null ? null : AUTH.matcher(auth);
        if (m == null || !m.matches() || !m.group(1).equals(validKey)) {
            send(ex, 401, "text/plain", "invalid key");
            return;
        }
        if (!m.group(2).equals(validToken)) {
            send(ex, 401, "text/plain", "invalid token");
            return;
        }
        if (member) {
            send(ex, 200, "application/json", "{\"id\":\"" + MEMBER_ID + "\",\"username\":\"" + USERNAME
                    + "\",\"fullName\":\"smallTech Bot\"}");
            return;
        }
        String token = ex.getRequestURI().getRawPath().substring("/1/tokens/".length());
        if (!token.equals(validToken)) {
            send(ex, 401, "text/plain", "invalid token");
            return;
        }
        send(ex, 200, "application/json", "{\"id\":\"tok1\",\"dateExpires\":"
                + (expires == null ? "null" : "\"" + expires + "\"") + "}");
    }

    private static void send(HttpExchange ex, int status, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
        if (b.length > 0) {
            ex.getResponseBody().write(b);
        }
        ex.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
