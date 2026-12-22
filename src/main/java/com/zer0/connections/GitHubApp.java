package com.zer0.connections;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Zer0's GitHub App (SMA-202): signs the app JWT (RS256, 9 minutes), reads an installation, checks that a person can
 * see an installation (OAuth during install), and mints installation tokens narrowed to the permissions asked for.
 * Tokens are cached per (installation, permissions) until 10 minutes before GitHub's expiry (one hour). Never logs a
 * key or a token.
 */
@Component
public class GitHubApp {

    private static final Logger log = LoggerFactory.getLogger(GitHubApp.class);
    private static final Duration REUSE_MARGIN = Duration.ofMinutes(10);

    /** An installation of the app: on an organisation or a user account. */
    public record Installation(long id, String accountLogin, String accountType) {}

    /** An installation token and when GitHub expires it. */
    public record Token(String value, Instant expiresAt) {}

    /** GitHub answered with an error, or could not be reached. The message is safe to show. */
    public static final class GitHubException extends RuntimeException {
        public GitHubException(String message) {
            super(message);
        }
    }

    private final GitHubSettings settings;
    private final HttpClient http;
    private final Clock clock;
    private final Map<String, Token> cache = new ConcurrentHashMap<>();
    private volatile PrivateKey key;

    @Autowired
    public GitHubApp(GitHubSettings settings) {
        this(settings, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(), Clock.systemUTC());
    }

    GitHubApp(GitHubSettings settings, HttpClient http, Clock clock) {
        this.settings = settings;
        this.http = http;
        this.clock = clock;
    }

    public GitHubSettings settings() {
        return settings;
    }

    public boolean configured() {
        return settings.configured();
    }

    /** Where an admin installs the app; GitHub sends them back to the app's setup URL with {@code state}. */
    public String installUrl(String state) {
        return settings.web() + "/apps/" + settings.slug() + "/installations/new?state="
                + URLEncoder.encode(state, StandardCharsets.UTF_8);
    }

    /** The app JWT GitHub expects for /app endpoints: iat 60 s back (clock drift), 9 minutes. */
    String appJwt() {
        Instant now = clock.instant();
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(settings.appId().strip())
                .issueTime(Date.from(now.minusSeconds(60))).expirationTime(Date.from(now.plusSeconds(540))).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
        try {
            jwt.sign(new RSASSASigner(privateKey()));
        } catch (JOSEException e) {
            throw new GitHubException("Zer0 could not sign in to GitHub as its app (check ZER0_GITHUB_APP_KEY).");
        }
        return jwt.serialize();
    }

    /** The installation, or empty when GitHub does not know it (404). */
    public Optional<Installation> installation(long id) {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(settings.api() + "/app/installations/" + id))
                .header("Authorization", "Bearer " + appJwt()).GET());
        if (r.statusCode() == 404) {
            return Optional.empty();
        }
        JsonObject o = ok(r, "read the installation");
        JsonObject account = o.has("account") && o.get("account").isJsonObject() ? o.getAsJsonObject("account")
                : new JsonObject();
        return Optional.of(new Installation(id, str(account, "login"), str(account, "type")));
    }

    /**
     * Whether the person who completed the install (their OAuth {@code code}, from "request user authorization during
     * installation") can see this installation. The person's GitHub token is used for this one check and then
     * revoked.
     */
    public boolean personSeesInstallation(String code, long installationId) {
        String form = "client_id=" + enc(settings.clientId()) + "&client_secret=" + enc(settings.clientSecret())
                + "&code=" + enc(code);
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(settings.web() + "/login/oauth/access_token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)));
        JsonObject o = ok(r, "check who installed the app");
        String userToken = str(o, "access_token");
        if (userToken == null) {
            return false;
        }
        try {
            for (int page = 1; page <= 10; page++) {
                HttpResponse<String> list = send(HttpRequest.newBuilder(URI.create(settings.api()
                        + "/user/installations?per_page=100&page=" + page))
                        .header("Authorization", "Bearer " + userToken).GET());
                JsonObject body = ok(list, "list the person's installations");
                JsonArray items = body.has("installations") ? body.getAsJsonArray("installations") : new JsonArray();
                for (JsonElement e : items) {
                    if (e.isJsonObject() && e.getAsJsonObject().has("id")
                            && e.getAsJsonObject().get("id").getAsLong() == installationId) {
                        return true;
                    }
                }
                if (items.size() < 100) {
                    return false;
                }
            }
            return false;
        } finally {
            revoke(userToken);
        }
    }

    private void revoke(String userToken) {
        try {
            String basic = Base64.getEncoder().encodeToString((settings.clientId() + ":" + settings.clientSecret())
                    .getBytes(StandardCharsets.UTF_8));
            JsonObject body = new JsonObject();
            body.addProperty("access_token", userToken);
            send(HttpRequest.newBuilder(URI.create(settings.api() + "/applications/" + settings.clientId() + "/token"))
                    .header("Authorization", "Basic " + basic).header("Content-Type", "application/json")
                    .method("DELETE", HttpRequest.BodyPublishers.ofString(body.toString())));
        } catch (RuntimeException e) {
            log.warn("github_user_token_revoke failed: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * An installation token with exactly these permissions (e.g. {@code contents=read, issues=write}); reused from
     * the cache while it has more than 10 minutes left.
     */
    public Token installationToken(long installationId, Map<String, String> permissions) {
        Map<String, String> sorted = new TreeMap<>(permissions);
        String cacheKey = installationId + " " + sorted;
        Token cached = cache.get(cacheKey);
        if (cached != null && cached.expiresAt().minus(REUSE_MARGIN).isAfter(clock.instant())) {
            return cached;
        }
        JsonObject perms = new JsonObject();
        sorted.forEach(perms::addProperty);
        JsonObject body = new JsonObject();
        body.add("permissions", perms);
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(settings.api() + "/app/installations/"
                + installationId + "/access_tokens"))
                .header("Authorization", "Bearer " + appJwt()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
        JsonObject o = ok(r, "get a GitHub token");
        String token = str(o, "token");
        String expires = str(o, "expires_at");
        if (token == null || expires == null) {
            throw new GitHubException("GitHub did not return a token.");
        }
        Token t = new Token(token, Instant.parse(expires));
        cache.put(cacheKey, t);
        return t;
    }

    /** Drops cached tokens of an installation (after a disconnect). */
    public void forget(long installationId) {
        cache.keySet().removeIf(k -> k.startsWith(installationId + " "));
    }

    private HttpResponse<String> send(HttpRequest.Builder b) {
        try {
            return http.send(b.header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28").header("User-Agent", "zer0")
                    .timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new GitHubException("GitHub could not be reached. Try again.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GitHubException("GitHub could not be reached. Try again.");
        }
    }

    private static JsonObject ok(HttpResponse<String> r, String what) {
        if (r.statusCode() / 100 != 2) {
            log.warn("github_call failed: {} status={}", what.replace(' ', '_'), r.statusCode());
            throw new GitHubException("GitHub refused to " + what + " (HTTP " + r.statusCode() + ").");
        }
        try {
            JsonElement e = JsonParser.parseString(r.body());
            return e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
        } catch (RuntimeException e) {
            throw new GitHubException("GitHub sent an answer Zer0 could not read.");
        }
    }

    private PrivateKey privateKey() {
        PrivateKey k = key;
        if (k == null) {
            k = parsePem(settings.privateKey());
            key = k;
        }
        return k;
    }

    /** A PEM RSA private key: PKCS#8 ("PRIVATE KEY") or PKCS#1 ("RSA PRIVATE KEY", what GitHub hands out). */
    static PrivateKey parsePem(String pem) {
        if (pem == null || pem.isBlank()) {
            throw new GitHubException("ZER0_GITHUB_APP_KEY is not set.");
        }
        boolean pkcs1 = pem.contains("BEGIN RSA PRIVATE KEY");
        String b64 = pem.replaceAll("-----(BEGIN|END)[A-Z ]+-----", "").replace("\\n", "").replaceAll("\\s", "");
        try {
            byte[] der = Base64.getDecoder().decode(b64);
            if (pkcs1) {
                der = wrapPkcs1(der);
            }
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (Exception e) {
            throw new GitHubException("ZER0_GITHUB_APP_KEY is not a readable RSA private key.");
        }
    }

    /** PKCS#1 RSAPrivateKey DER → PKCS#8 PrivateKeyInfo DER (version 0, rsaEncryption, OCTET STRING). */
    private static byte[] wrapPkcs1(byte[] pkcs1) {
        byte[] algorithm = {0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01,
                0x01, 0x01, 0x05, 0x00};
        byte[] version = {0x02, 0x01, 0x00};
        byte[] octet = der((byte) 0x04, pkcs1);
        byte[] inner = new byte[version.length + algorithm.length + octet.length];
        System.arraycopy(version, 0, inner, 0, version.length);
        System.arraycopy(algorithm, 0, inner, version.length, algorithm.length);
        System.arraycopy(octet, 0, inner, version.length + algorithm.length, octet.length);
        return der((byte) 0x30, inner);
    }

    private static byte[] der(byte tag, byte[] content) {
        int n = content.length;
        byte[] len;
        if (n < 0x80) {
            len = new byte[] {(byte) n};
        } else if (n < 0x100) {
            len = new byte[] {(byte) 0x81, (byte) n};
        } else if (n < 0x10000) {
            len = new byte[] {(byte) 0x82, (byte) (n >> 8), (byte) n};
        } else {
            len = new byte[] {(byte) 0x83, (byte) (n >> 16), (byte) (n >> 8), (byte) n};
        }
        byte[] out = new byte[1 + len.length + n];
        out[0] = tag;
        System.arraycopy(len, 0, out, 1, len.length);
        System.arraycopy(content, 0, out, 1 + len.length, n);
        return out;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s.strip(), StandardCharsets.UTF_8);
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : null;
    }
}
