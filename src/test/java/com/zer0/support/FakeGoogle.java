package com.zer0.support;

import com.google.gson.Gson;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Google's OIDC endpoints on localhost: a token endpoint that answers a registered code with an ID token signed by
 * this server's RSA key, and the JWKS for it. Records every token request (form fields).
 */
public final class FakeGoogle implements AutoCloseable {

    public static final String CLIENT_ID = "zer0-test.apps.googleusercontent.com";
    public static final String CLIENT_SECRET = "google-test-secret";

    /** What Google would say about the person behind a code. */
    public record Person(String sub, String email, boolean emailVerified, String name, String hd) {}

    private record Pending(Person person, String nonce, String issuer, String audience, String refreshToken,
            String scope) {

        Pending(Person person, String nonce, String issuer, String audience) {
            this(person, nonce, issuer, audience, null, null);
        }
    }

    /** SMA-190: refresh tokens Google knows, with the scopes they were granted (space-separated). */
    public final Map<String, String> refreshTokens = new ConcurrentHashMap<>();
    public final List<String> revoked = new CopyOnWriteArrayList<>();

    /** SMA-190 Workspace: the scopes the Workspace admin approved for Zer0's client, and who Zer0 acted as. */
    public final java.util.Set<String> approvedScopes = ConcurrentHashMap.newKeySet();
    public final List<String> delegatedAs = new CopyOnWriteArrayList<>();
    public final List<String> signedFor = new CopyOnWriteArrayList<>();

    private static final Gson GSON = new Gson();
    private final HttpServer server;
    private final RSAKey key;
    private final Map<String, Pending> codes = new ConcurrentHashMap<>();
    public final List<Map<String, String>> tokenRequests = new CopyOnWriteArrayList<>();

    public FakeGoogle() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("google-test").generate();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", this::token);
        server.createContext("/metadata/token", ex -> send(ex, 200, "{\"access_token\":\"meta-token\"}"));
        server.createContext("/v1/projects/-/serviceAccounts/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!"Bearer meta-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                send(ex, 403, "{}");
                return;
            }
            signedFor.add(URLDecoder.decode(ex.getRequestURI().getRawPath(), StandardCharsets.UTF_8));
            String payload = GSON.fromJson(body, com.google.gson.JsonObject.class).get("payload").getAsString();
            String jwt = "e30." + java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
            send(ex, 200, "{\"keyId\":\"k\",\"signedJwt\":\"" + jwt + "\"}");
        });
        server.createContext("/revoke", ex -> {
            String form = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String token = URLDecoder.decode(form.replaceFirst("^token=", ""), StandardCharsets.UTF_8);
            revoked.add(token);
            refreshTokens.remove(token);
            send(ex, 200, "{}");
        });
        server.createContext("/jwks", ex -> send(ex, 200, GSON.toJson(new JWKSet(key.toPublicJWK()).toJSONObject())));
        server.start();
    }

    public String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Google will answer this code with an ID token for the person, carrying this nonce. */
    public void willAnswer(String code, Person person, String nonce) {
        codes.put(code, new Pending(person, nonce, "https://accounts.google.com", CLIENT_ID));
    }

    /** A connect (SMA-190): the code also gives a refresh token for these Google scopes. */
    public void willConnect(String code, Person person, String nonce, String refreshToken, String scope) {
        codes.put(code, new Pending(person, nonce, "https://accounts.google.com", CLIENT_ID, refreshToken, scope));
        refreshTokens.put(refreshToken, scope);
    }

    /** Same, with a wrong issuer or audience, to test that Zer0 refuses it. */
    public void willAnswer(String code, Person person, String nonce, String issuer, String audience) {
        codes.put(code, new Pending(person, nonce, issuer, audience));
    }

    private void token(HttpExchange ex) throws IOException {
        Map<String, String> form = new HashMap<>();
        for (String pair : new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                form.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        tokenRequests.add(form);
        if ("urn:ietf:params:oauth:grant-type:jwt-bearer".equals(form.get("grant_type"))) {
            String[] parts = form.getOrDefault("assertion", "").split("\\.");
            com.google.gson.JsonObject claims = GSON.fromJson(new String(java.util.Base64.getUrlDecoder()
                    .decode(parts[1]), StandardCharsets.UTF_8), com.google.gson.JsonObject.class);
            for (String sc : claims.get("scope").getAsString().split(" ")) {
                if (!approvedScopes.contains(sc)) {
                    send(ex, 401, "{\"error\":\"unauthorized_client\",\"error_description\":\"Client is "
                            + "unauthorized to retrieve access tokens using this method\"}");
                    return;
                }
            }
            delegatedAs.add(claims.get("sub").getAsString() + " " + claims.get("scope").getAsString());
            send(ex, 200, "{\"access_token\":\"ya29.dwd-" + tokenRequests.size()
                    + "\",\"token_type\":\"Bearer\",\"expires_in\":3599}");
            return;
        }
        if ("refresh_token".equals(form.get("grant_type"))) {
            String granted = refreshTokens.get(form.getOrDefault("refresh_token", ""));
            if (granted == null || !CLIENT_SECRET.equals(form.get("client_secret"))) {
                send(ex, 400, "{\"error\":\"invalid_grant\"}");
                return;
            }
            List<String> have = List.of(granted.split(" "));
            for (String s : form.getOrDefault("scope", "").split(" ")) {
                if (!s.isEmpty() && !have.contains(s)) {
                    send(ex, 400, "{\"error\":\"invalid_scope\"}");
                    return;
                }
            }
            send(ex, 200, "{\"access_token\":\"ya29.lent-" + tokenRequests.size() + "\",\"token_type\":\"Bearer\","
                    + "\"expires_in\":3599,\"scope\":\"" + form.getOrDefault("scope", granted) + "\"}");
            return;
        }
        Pending p = codes.remove(form.getOrDefault("code", ""));
        if (p == null || !CLIENT_SECRET.equals(form.get("client_secret")) || form.get("code_verifier") == null) {
            send(ex, 400, "{\"error\":\"invalid_grant\"}");
            return;
        }
        try {
            JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().issuer(p.issuer()).audience(p.audience())
                    .subject(p.person().sub()).claim("email", p.person().email())
                    .claim("email_verified", p.person().emailVerified()).claim("name", p.person().name())
                    .claim("nonce", p.nonce()).issueTime(new Date())
                    .expirationTime(new Date(System.currentTimeMillis() + 3_600_000));
            if (p.person().hd() != null) {
                claims.claim("hd", p.person().hd());
            }
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
                    claims.build());
            jwt.sign(new RSASSASigner(key));
            String extra = p.refreshToken() == null ? "" : ",\"refresh_token\":\"" + p.refreshToken()
                    + "\",\"scope\":\"openid https://www.googleapis.com/auth/userinfo.email " + p.scope() + "\"";
            send(ex, 200, "{\"access_token\":\"ya29.x\",\"token_type\":\"Bearer\",\"expires_in\":3599,\"id_token\":\""
                    + jwt.serialize() + "\"" + extra + "}");
        } catch (Exception e) {
            send(ex, 500, "{\"error\":\"server_error\"}");
        }
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
