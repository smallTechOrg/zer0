package com.zer0.support;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * GitHub's API and OAuth endpoints on localhost, for Zer0's GitHub App (SMA-202). App calls must carry an app JWT
 * signed by {@link #privateKeyPem()} with iss = {@link #APP_ID}. The OAuth code {@code good-code} belongs to a person
 * who can see the installations in {@link #visible}.
 */
public final class FakeGitHub implements AutoCloseable {

    public static final String APP_ID = "123456";
    public static final String CLIENT_ID = "Iv1.zer0test";
    public static final String CLIENT_SECRET = "gh-client-secret-test";
    public static final long INSTALLATION = 4242L;

    private final HttpServer server;
    private final KeyPair keys;
    public final Set<Long> visible = ConcurrentHashMap.newKeySet();
    public final Map<Long, String> accounts = new ConcurrentHashMap<>(Map.of(INSTALLATION, "smallTechOrg"));
    /** The permissions of every token request, as JSON. */
    public final List<String> tokenRequests = new CopyOnWriteArrayList<>();
    public final AtomicInteger revoked = new AtomicInteger();
    private final AtomicInteger serial = new AtomicInteger();

    public FakeGitHub() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        keys = g.generateKeyPair();
        visible.add(INSTALLATION);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/login/oauth/access_token", this::oauth);
        server.createContext("/user/installations", this::userInstallations);
        server.createContext("/applications/", ex -> {
            revoked.incrementAndGet();
            send(ex, 204, "");
        });
        server.createContext("/app/installations/", this::installations);
        server.start();
    }

    public String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** The app's private key as GitHub hands it out (PKCS#1, "RSA PRIVATE KEY"). */
    public String privateKeyPem() {
        return pem("RSA PRIVATE KEY", Pkcs1.fromPkcs8(keys.getPrivate().getEncoded()));
    }

    /** The same key as PKCS#8. */
    public String privateKeyPkcs8Pem() {
        return pem("PRIVATE KEY", keys.getPrivate().getEncoded());
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    private boolean appAuthorized(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h == null || !h.startsWith("Bearer ")) {
            return false;
        }
        try {
            SignedJWT jwt = SignedJWT.parse(h.substring(7));
            return jwt.verify(new RSASSAVerifier((RSAPublicKey) keys.getPublic()))
                    && APP_ID.equals(jwt.getJWTClaimsSet().getIssuer())
                    && jwt.getJWTClaimsSet().getExpirationTime().toInstant().isAfter(Instant.now());
        } catch (Exception e) {
            return false;
        }
    }

    private void oauth(HttpExchange ex) throws IOException {
        String form = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        boolean ok = form.contains("client_id=" + java.net.URLEncoder.encode(CLIENT_ID, StandardCharsets.UTF_8))
                && form.contains("client_secret=" + CLIENT_SECRET) && form.contains("code=good-code");
        send(ex, 200, ok ? "{\"access_token\":\"ghu_person\",\"token_type\":\"bearer\"}"
                : "{\"error\":\"bad_verification_code\"}");
    }

    private void userInstallations(HttpExchange ex) throws IOException {
        if (!"Bearer ghu_person".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
            send(ex, 401, "{}");
            return;
        }
        StringBuilder items = new StringBuilder();
        for (Long id : visible) {
            items.append(items.isEmpty() ? "" : ",").append("{\"id\":").append(id).append('}');
        }
        send(ex, 200, "{\"total_count\":" + visible.size() + ",\"installations\":[" + items + "]}");
    }

    private void installations(HttpExchange ex) throws IOException {
        if (!appAuthorized(ex)) {
            send(ex, 401, "{\"message\":\"bad app jwt\"}");
            return;
        }
        String[] parts = ex.getRequestURI().getPath().split("/");
        long id = Long.parseLong(parts[3]);
        String login = accounts.get(id);
        if (login == null) {
            send(ex, 404, "{\"message\":\"Not Found\"}");
            return;
        }
        if (parts.length == 4 && "GET".equals(ex.getRequestMethod())) {
            send(ex, 200, "{\"id\":" + id + ",\"account\":{\"login\":\"" + login + "\",\"type\":\"Organization\"}}");
            return;
        }
        if (parts.length == 5 && "access_tokens".equals(parts[4]) && "POST".equals(ex.getRequestMethod())) {
            JsonObject body = JsonParser.parseString(new String(ex.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            tokenRequests.add(body.get("permissions").toString());
            send(ex, 201, "{\"token\":\"ghs_test" + serial.incrementAndGet() + "\",\"expires_at\":\""
                    + Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + "\"}");
            return;
        }
        send(ex, 404, "{}");
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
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

    /** Extracts the PKCS#1 RSAPrivateKey from a PKCS#8 PrivateKeyInfo (the OCTET STRING after the algorithm). */
    static final class Pkcs1 {
        static byte[] fromPkcs8(byte[] der) {
            int[] pos = {0};
            readHeader(der, pos); // SEQUENCE
            skip(der, pos); // version
            skip(der, pos); // algorithm
            int len = readHeader(der, pos); // OCTET STRING
            return java.util.Arrays.copyOfRange(der, pos[0], pos[0] + len);
        }

        private static int readHeader(byte[] d, int[] pos) {
            pos[0]++; // tag
            int b = d[pos[0]++] & 0xff;
            if (b < 0x80) {
                return b;
            }
            int n = b & 0x7f;
            int len = 0;
            for (int i = 0; i < n; i++) {
                len = (len << 8) | (d[pos[0]++] & 0xff);
            }
            return len;
        }

        private static void skip(byte[] d, int[] pos) {
            int len = readHeader(d, pos);
            pos[0] += len;
        }
    }
}
