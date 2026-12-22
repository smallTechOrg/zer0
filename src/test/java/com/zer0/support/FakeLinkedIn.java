package com.zer0.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * LinkedIn's OAuth and REST API on localhost, for the LinkedIn page connection (spec/identity.md C.7). No live calls:
 * the tenant's LinkedIn app is not approved yet.
 * <ul>
 * <li>{@code POST /oauth/v2/accessToken}: {@code authorization_code} with a code in {@link #codes} and the app's
 * {@link #CLIENT_ID}/{@link #CLIENT_SECRET} gives an access token ({@link #expiresIn} seconds) and, when
 * {@link #issueRefresh}, a refresh token (one year); {@code refresh_token} with a live refresh token gives a new access
 * token. Anything else is 400 {@code invalid_grant}/{@code invalid_client}.</li>
 * <li>{@code GET /rest/organizationAcls?q=roleAssignee…} and {@code GET /rest/organizations/{id}} with a live access
 * token and both version headers: the pages in {@link #pages}.</li>
 * </ul>
 * {@link #down} makes every call answer 503; {@link #refreshRejected} makes refreshes answer 400.
 */
public final class FakeLinkedIn implements AutoCloseable {

    public static final String CLIENT_ID = "86abcdefghijkl";
    public static final String CLIENT_SECRET = "WPL_AP1.secret-value-0123456789";
    public static final String CODE = "AQcode-ana-0123456789";

    private final HttpServer server;
    public final Set<String> codes = ConcurrentHashMap.newKeySet();
    /** Live access tokens and refresh tokens. */
    public final Set<String> access = ConcurrentHashMap.newKeySet();
    public final Set<String> refresh = ConcurrentHashMap.newKeySet();
    /** organization id → localizedName, in order. */
    public final Map<String, String> pages = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
    public final AtomicBoolean issueRefresh = new AtomicBoolean();
    public final AtomicBoolean refreshRejected = new AtomicBoolean();
    public final AtomicBoolean down = new AtomicBoolean();
    public volatile long expiresIn;
    public final AtomicInteger issued = new AtomicInteger();
    public final AtomicInteger refreshCalls = new AtomicInteger();
    /** The last token request's form and the last REST call's LinkedIn-Version header. */
    public volatile Map<String, String> lastTokenForm = Map.of();
    public volatile String lastVersion;

    public FakeLinkedIn() throws IOException {
        reset();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth/v2/accessToken", this::token);
        server.createContext("/rest/organizationAcls", this::acls);
        server.createContext("/rest/organizations/", this::organization);
        server.start();
    }

    public void reset() {
        codes.clear();
        codes.add(CODE);
        access.clear();
        refresh.clear();
        pages.clear();
        pages.put("1001", "smallTech");
        pages.put("1002", "smallTech Labs");
        issueRefresh.set(false);
        refreshRejected.set(false);
        down.set(false);
        expiresIn = 5_184_000; // 60 days
        issued.set(0);
        refreshCalls.set(0);
        lastTokenForm = Map.of();
        lastVersion = null;
    }

    public String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void token(HttpExchange ex) throws IOException {
        if (down.get()) {
            send(ex, 503, "{\"error\":\"unavailable\"}");
            return;
        }
        if (!"POST".equals(ex.getRequestMethod())) {
            send(ex, 405, "{}");
            return;
        }
        Map<String, String> form = new LinkedHashMap<>();
        for (String pair : new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                form.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        lastTokenForm = form;
        if (!CLIENT_ID.equals(form.get("client_id")) || !CLIENT_SECRET.equals(form.get("client_secret"))) {
            send(ex, 401, "{\"error\":\"invalid_client\",\"error_description\":\"Client authentication failed\"}");
            return;
        }
        String grant = form.get("grant_type");
        if ("authorization_code".equals(grant)) {
            if (!codes.remove(String.valueOf(form.get("code"))) || form.get("redirect_uri") == null) {
                send(ex, 400, "{\"error\":\"invalid_grant\"}");
                return;
            }
        } else if ("refresh_token".equals(grant)) {
            refreshCalls.incrementAndGet();
            if (refreshRejected.get() || !refresh.contains(String.valueOf(form.get("refresh_token")))) {
                send(ex, 400, "{\"error\":\"invalid_grant\"}");
                return;
            }
        } else {
            send(ex, 400, "{\"error\":\"unsupported_grant_type\"}");
            return;
        }
        int n = issued.incrementAndGet();
        String at = "AQV-access-" + n;
        access.add(at);
        StringBuilder b = new StringBuilder("{\"access_token\":\"" + at + "\",\"expires_in\":" + expiresIn
                + ",\"scope\":\"r_organization_social,rw_organization_admin,w_organization_social\"");
        if (issueRefresh.get()) {
            String rt = "refresh_token".equals(grant) ? form.get("refresh_token") : "AQX-refresh-" + n;
            refresh.add(rt);
            b.append(",\"refresh_token\":\"").append(rt).append("\",\"refresh_token_expires_in\":31536000");
        }
        send(ex, 200, b.append('}').toString());
    }

    private boolean authorized(HttpExchange ex) throws IOException {
        if (down.get()) {
            send(ex, 503, "{}");
            return false;
        }
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        lastVersion = ex.getRequestHeaders().getFirst("LinkedIn-Version");
        if (auth == null || !auth.startsWith("Bearer ") || !access.contains(auth.substring(7))) {
            send(ex, 401, "{\"status\":401,\"serviceErrorCode\":65600,\"message\":\"Invalid access token\"}");
            return false;
        }
        if (lastVersion == null || !"2.0.0".equals(ex.getRequestHeaders().getFirst("X-Restli-Protocol-Version"))) {
            send(ex, 400, "{\"status\":400,\"message\":\"missing version headers\"}");
            return false;
        }
        return true;
    }

    private void acls(HttpExchange ex) throws IOException {
        if (!authorized(ex)) {
            return;
        }
        String q = String.valueOf(ex.getRequestURI().getRawQuery());
        if (!q.contains("q=roleAssignee") || !q.contains("role=ADMINISTRATOR") || !q.contains("state=APPROVED")) {
            send(ex, 400, "{\"status\":400}");
            return;
        }
        StringBuilder b = new StringBuilder("{\"paging\":{\"count\":10,\"start\":0},\"elements\":[");
        boolean first = true;
        synchronized (pages) {
            for (String id : pages.keySet()) {
                b.append(first ? "" : ",").append("{\"roleAssignee\":\"urn:li:person:abc\",\"state\":\"APPROVED\","
                        + "\"role\":\"ADMINISTRATOR\",\"organization\":\"urn:li:organization:").append(id).append("\"}");
                first = false;
            }
        }
        send(ex, 200, b.append("]}").toString());
    }

    private void organization(HttpExchange ex) throws IOException {
        if (!authorized(ex)) {
            return;
        }
        String id = ex.getRequestURI().getPath().substring("/rest/organizations/".length());
        String name = pages.get(id);
        if (name == null) {
            send(ex, 404, "{\"status\":404}");
            return;
        }
        send(ex, 200, "{\"id\":" + id + ",\"localizedName\":\"" + name + "\",\"vanityName\":\"x\"}");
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
