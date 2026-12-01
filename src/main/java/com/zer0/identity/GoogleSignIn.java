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
        public GoogleException(String message) {
            super(message);
        }
    }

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
