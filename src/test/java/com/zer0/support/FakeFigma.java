package com.zer0.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Figma's REST API on localhost, for the Figma connection (spec/identity.md C.6): {@code GET /v1/me} with the token
 * in {@code X-Figma-Token}. A token in {@link #accounts} is accepted and answers with that email (handle
 * {@code <email before @>}); any other token gets 403. {@link #down} makes every call answer 503.
 */
public final class FakeFigma implements AutoCloseable {

    public static final String TOKEN = "figd_test_token_ana_0123456789";
    public static final String TOKEN2 = "figd_test_token_design_0123456789";

    private final HttpServer server;
    /** token → email. */
    public final Map<String, String> accounts = new ConcurrentHashMap<>();
    public final AtomicInteger meCalls = new AtomicInteger();
    public final AtomicBoolean down = new AtomicBoolean();

    public FakeFigma() throws IOException {
        reset();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/me", this::me);
        server.start();
    }

    public void reset() {
        accounts.clear();
        accounts.put(TOKEN, "ana@smalltech.in");
        accounts.put(TOKEN2, "design@smalltech.in");
        meCalls.set(0);
        down.set(false);
    }

    public String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void me(HttpExchange ex) throws IOException {
        meCalls.incrementAndGet();
        if (down.get()) {
            send(ex, 503, "{\"status\":503,\"err\":\"unavailable\"}");
            return;
        }
        String token = ex.getRequestHeaders().getFirst("X-Figma-Token");
        String email = token == null ? null : accounts.get(token);
        if (email == null) {
            send(ex, 403, "{\"status\":403,\"err\":\"Invalid token\"}");
            return;
        }
        send(ex, 200, "{\"id\":\"1234\",\"email\":\"" + email + "\",\"handle\":\""
                + email.substring(0, email.indexOf('@')) + "\",\"img_url\":\"https://example.invalid/a.png\"}");
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
