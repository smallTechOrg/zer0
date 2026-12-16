package com.zer0.identity;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import com.zer0.config.Zer0Properties;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Zer0's own sign-in: OpenID Connect with Google (authorization code + PKCE, state and nonce). The ID token Google
 * returns is verified against Google's JWKS (signature, issuer, audience, expiry, nonce) and must carry a verified
 * email. Error messages never contain a code, a token or the client secret.
 */
@Component
public class GoogleSignIn {

    /** Who signed in, as Google says. {@code hd} is the hosted domain of a Google Workspace account (else null). */
    public record GoogleIdentity(String sub, String email, boolean emailVerified, String name, String picture,
            String hd) {}

    public static class GoogleException extends RuntimeException {
        /** Google's error code (e.g. invalid_grant), or null. */
        public final String error;

        public GoogleException(String message) {
            this(message, null);
        }

        public GoogleException(String message, String error) {
            super(message);
            this.error = error;
        }
    }

    /** A connect (SMA-190): who granted it, the refresh token, and every Google scope now granted. */
    public record Connected(GoogleIdentity identity, String refreshToken, Set<String> scopes) {}

    /** A short-lived Google access token. */
    public record AccessToken(String value, long expiresIn, Set<String> scopes) {}

    public static final String CALLBACK_PATH = "/auth/google/callback";
    private static final Set<String> GOOGLE_ISSUERS = Set.of("https://accounts.google.com", "accounts.google.com");

    private final Zer0Properties.Identity settings;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private volatile DefaultJWTProcessor<SecurityContext> processor;

    public GoogleSignIn(Zer0Properties props) {
        this.settings = props.identity();
    }

    public boolean configured() {
        return settings.googleConfigured();
    }

    public String redirectUri() {
        return settings.issuer() + CALLBACK_PATH;
    }

    /** Where to send the browser: Google's authorization endpoint with our state, nonce and PKCE challenge. */
    public String authorizationUrl(String state, String nonce, String codeChallenge) {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("response_type", "code");
        q.put("client_id", settings.google().clientId());
        q.put("redirect_uri", redirectUri());
        q.put("scope", "openid email profile");
        q.put("state", state);
        q.put("nonce", nonce);
        q.put("code_challenge", codeChallenge);
        q.put("code_challenge_method", "S256");
        q.put("prompt", "select_account");
        return settings.google().authorizationUri() + "?" + form(q);
    }

    /**
     * Where to send the browser to connect Google for agents (SMA-190): offline access (a refresh token), consent
     * asked every time (so Google returns the refresh token), and the scopes granted before kept
     * (include_granted_scopes). {@code loginHint} preselects the person's account.
     */
    public String connectUrl(String state, String nonce, String codeChallenge, Set<String> googleScopes,
            String loginHint) {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("response_type", "code");
        q.put("client_id", settings.google().clientId());
        q.put("redirect_uri", redirectUri());
        q.put("scope", "openid email " + String.join(" ", googleScopes));
        q.put("state", state);
        q.put("nonce", nonce);
        q.put("code_challenge", codeChallenge);
        q.put("code_challenge_method", "S256");
        q.put("access_type", "offline");
        q.put("include_granted_scopes", "true");
        q.put("prompt", "consent");
        if (loginHint != null) {
            q.put("login_hint", loginHint);
        }
        return settings.google().authorizationUri() + "?" + form(q);
    }

    /** Finishes a connect: verifies the ID token and returns the refresh token and granted scopes. */
    public Connected exchangeConnection(String code, String codeVerifier, String expectedNonce) {
        JsonObject json = post(settings.google().tokenUri(), codeForm(code, codeVerifier), "accept the connection");
        if (json.get("id_token") == null || !json.get("id_token").isJsonPrimitive()) {
            throw new GoogleException("Google did not say who connected");
        }
        GoogleIdentity who = verify(json.get("id_token").getAsString(), expectedNonce);
        String refresh = string(json, "refresh_token");
        if (refresh == null) {
            throw new GoogleException("Google did not give offline access. Remove Zer0 at "
                    + "myaccount.google.com/permissions and connect again.");
        }
        return new Connected(who, refresh, scopes(string(json, "scope")));
    }

    /** A new access token from a refresh token, narrowed to these Google scopes (each must have been granted). */
    public AccessToken refresh(String refreshToken, Set<String> googleScopes) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("grant_type", "refresh_token");
        body.put("refresh_token", refreshToken);
        body.put("client_id", settings.google().clientId());
        body.put("client_secret", settings.google().clientSecret());
        body.put("scope", String.join(" ", googleScopes));
        JsonObject json = post(settings.google().tokenUri(), body, "give access");
        String token = string(json, "access_token");
        if (token == null) {
            throw new GoogleException("Google did not give access");
        }
        long expires = json.get("expires_in") != null && json.get("expires_in").isJsonPrimitive()
                ? json.get("expires_in").getAsLong() : 3600;
        Set<String> granted = scopes(string(json, "scope"));
        return new AccessToken(token, expires, granted.isEmpty() ? googleScopes : granted);
    }

    /** Asks Google to revoke a refresh token (and the access it gave). Failures are ignored: the row goes anyway. */
    public void revoke(String refreshToken) {
        try {
            String uri = settings.google().tokenUri().replaceAll("/token$", "/revoke");
            http.send(HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("token", refreshToken)))).build(),
                    HttpResponse.BodyHandlers.discarding());
        } catch (IOException e) {
            // best effort
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Map<String, String> codeForm(String code, String codeVerifier) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("grant_type", "authorization_code");
        body.put("code", code);
        body.put("redirect_uri", redirectUri());
        body.put("client_id", settings.google().clientId());
        body.put("client_secret", settings.google().clientSecret());
        body.put("code_verifier", codeVerifier);
        return body;
    }

    /** POSTs a form to Google and returns the JSON answer; a non-200 answer throws with Google's error code. */
    private JsonObject post(String uri, Map<String, String> body, String what) {
        HttpResponse<String> response;
        try {
            response = http.send(HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(form(body))).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new GoogleException("Google could not be reached (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GoogleException("interrupted");
        }
        JsonObject json;
        try {
            JsonElement parsed = JsonParser.parseString(response.body());
            json = parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
        } catch (RuntimeException e) {
            json = new JsonObject();
        }
        if (response.statusCode() != 200) {
            String error = string(json, "error");
            String clean = error == null ? null : error.replaceAll("[^A-Za-z0-9_ .-]", "");
            throw new GoogleException("Google did not " + what + " (" + (clean == null ? "HTTP "
                    + response.statusCode() : clean) + ")", clean);
        }
        return json;
    }

    private static String string(JsonObject o, String k) {
        return o.get(k) != null && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : null;
    }

    private static Set<String> scopes(String spaceSeparated) {
        Set<String> out = new java.util.LinkedHashSet<>();
        if (spaceSeparated != null) {
            for (String s : spaceSeparated.trim().split("\\s+")) {
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    /** Exchanges Google's code for its ID token and verifies it. */
    public GoogleIdentity exchange(String code, String codeVerifier, String expectedNonce) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("grant_type", "authorization_code");
        body.put("code", code);
        body.put("redirect_uri", redirectUri());
        body.put("client_id", settings.google().clientId());
        body.put("client_secret", settings.google().clientSecret());
        body.put("code_verifier", codeVerifier);
        HttpResponse<String> response;
        try {
            response = http.send(HttpRequest.newBuilder(URI.create(settings.google().tokenUri()))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(form(body))).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new GoogleException("Google could not be reached (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GoogleException("interrupted");
        }
        JsonObject json;
        try {
            JsonElement parsed = JsonParser.parseString(response.body());
            json = parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
        } catch (RuntimeException e) {
            json = new JsonObject();
        }
        if (response.statusCode() != 200 || json.get("id_token") == null || !json.get("id_token").isJsonPrimitive()) {
            String error = json.get("error") != null && json.get("error").isJsonPrimitive()
                    ? json.get("error").getAsString() : "HTTP " + response.statusCode();
            throw new GoogleException("Google did not accept the sign-in (" + error.replaceAll("[^A-Za-z0-9_ .-]", "") + ")");
        }
        return verify(json.get("id_token").getAsString(), expectedNonce);
    }

    GoogleIdentity verify(String idToken, String expectedNonce) {
        JWTClaimsSet claims;
        try {
            claims = processor().process(idToken, null);
        } catch (Exception e) {
            throw new GoogleException("Google's ID token did not verify (" + e.getClass().getSimpleName() + ")");
        }
        try {
            if (!GOOGLE_ISSUERS.contains(claims.getIssuer()) && !settings.google().issuer().equals(claims.getIssuer())) {
                throw new GoogleException("Google's ID token has the wrong issuer");
            }
            String nonce = claims.getStringClaim("nonce");
            if (nonce == null || !Secrets.equal(nonce, expectedNonce)) {
                throw new GoogleException("Google's ID token has the wrong nonce");
            }
            Boolean verified = claims.getBooleanClaim("email_verified");
            String email = claims.getStringClaim("email");
            if (email == null || email.isBlank()) {
                throw new GoogleException("Google did not share an email address");
            }
            return new GoogleIdentity(claims.getSubject(), email.strip(), Boolean.TRUE.equals(verified),
                    claims.getStringClaim("name"), claims.getStringClaim("picture"), claims.getStringClaim("hd"));
        } catch (java.text.ParseException e) {
            throw new GoogleException("Google's ID token has malformed claims");
        }
    }

    private DefaultJWTProcessor<SecurityContext> processor() throws java.net.MalformedURLException {
        DefaultJWTProcessor<SecurityContext> p = processor;
        if (p == null) {
            JWKSource<SecurityContext> keys = JWKSourceBuilder
                    .create(URI.create(settings.google().jwksUri()).toURL()).retrying(true).build();
            p = new DefaultJWTProcessor<>();
            p.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, keys));
            p.setJWTClaimsSetVerifier(new DefaultJWTClaimsVerifier<>(settings.google().clientId(), null,
                    Set.of("sub", "iss", "exp", "iat", "email")));
            processor = p;
        }
        return p;
    }

    static String form(Map<String, String> values) {
        return values.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
