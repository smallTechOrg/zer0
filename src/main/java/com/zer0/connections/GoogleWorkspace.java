package com.zer0.connections;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.zer0.identity.GoogleSignIn;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * A tenant's Google Workspace access through Zer0's own domain-wide delegation identity (SMA-190): the main way agents
 * get Google access. The tenant's Workspace admin approves Zer0's client ID once in the Google Admin console; Zer0
 * checks which scopes work and stores them on the tenant. A lent token acts as the person asking, whose verified email
 * must be in the tenant's Google domain. Keyless: Zer0's runtime (zer0-run) has Google sign the JWT for the
 * delegation account through the IAM Credentials API (signJwt). Never logs a token.
 */
@Component
public class GoogleWorkspace {

    private static final Logger log = LoggerFactory.getLogger(GoogleWorkspace.class);
    private static final Gson GSON = new Gson();
    static final Duration JWT_LIFETIME = Duration.ofMinutes(10);
    /** A cached token is used until this long before it expires. */
    static final Duration MARGIN = Duration.ofMinutes(5);
    static final String JWT_BEARER = "urn:ietf:params:oauth:grant-type:jwt-bearer";

    /** Why a token could not be had, in words for an admin or the person. */
    public static final class Refused extends RuntimeException {
        public final String reason;

        Refused(String reason, String message) {
            super(message, null, false, false);
            this.reason = reason;
        }
    }

    private record Cached(GoogleSignIn.AccessToken token, Instant expiresAt) {}

    private final JdbcClient jdbc;
    private final String serviceAccount;
    private final String clientId;
    private final String iamBase;
    private final String metadataTokenUrl;
    private final String tokenUri;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    @Autowired
    public GoogleWorkspace(JdbcClient jdbc, com.zer0.config.Zer0Properties props,
            @Value("${zer0.google-workspace.service-account:}") String serviceAccount,
            @Value("${zer0.google-workspace.client-id:}") String clientId,
            @Value("${zer0.google-workspace.iam-base:https://iamcredentials.googleapis.com}") String iamBase,
            @Value("${zer0.google-workspace.metadata-token-url:http://metadata.google.internal/computeMetadata/v1/"
                    + "instance/service-accounts/default/token}") String metadataTokenUrl) {
        this(jdbc, serviceAccount, clientId, iamBase, metadataTokenUrl, props.identity().google().tokenUri(),
                Clock.systemUTC());
    }

    GoogleWorkspace(JdbcClient jdbc, String serviceAccount, String clientId, String iamBase, String metadataTokenUrl,
            String tokenUri, Clock clock) {
        this.jdbc = jdbc;
        this.serviceAccount = serviceAccount == null ? "" : serviceAccount.strip();
        this.clientId = clientId == null ? "" : clientId.strip();
        this.iamBase = iamBase.replaceAll("/+$", "");
        this.metadataTokenUrl = metadataTokenUrl;
        this.tokenUri = tokenUri;
        this.clock = clock;
    }

    /** Whether Zer0 has a delegation identity on this server. */
    public boolean configured() {
        return !serviceAccount.isEmpty();
    }

    /** The client ID a Workspace admin approves (Admin console › Security › API controls › Domain-wide delegation). */
    public String clientId() {
        return clientId;
    }

    // ---- per tenant ----

    /** The Google scopes approved for the tenant (empty = Workspace access is off). */
    public Set<String> approved(String tenant) {
        return jdbc.sql("SELECT google_workspace_scopes FROM tenant WHERE slug = ?").param(tenant)
                .query((rs, i) -> Set.of((String[]) rs.getArray(1).getArray())).optional().orElse(Set.of());
    }

    public Optional<Instant> checkedAt(String tenant) {
        return jdbc.sql("SELECT google_workspace_checked_at FROM tenant WHERE slug = ?").param(tenant)
                .query((rs, i) -> rs.getObject(1, java.time.OffsetDateTime.class)).optional()
                .filter(java.util.Objects::nonNull).map(java.time.OffsetDateTime::toInstant);
    }

    /** True when the person's email is in the tenant's Google domain and the tenant has Workspace access. */
    public boolean covers(String tenant, String domain, String email) {
        return configured() && inDomain(domain, email) && !approved(tenant).isEmpty();
    }

    public static boolean inDomain(String domain, String email) {
        if (domain == null || domain.isBlank() || email == null) {
            return false;
        }
        int at = email.lastIndexOf('@');
        return at > 0 && email.substring(at + 1).toLowerCase(Locale.ROOT).equals(domain.strip().toLowerCase(Locale.ROOT));
    }

    /**
     * Checks, scope by scope, what the tenant's admin approved, by asking for a token that acts as {@code asEmail} (the
     * admin, in the domain). Stores the approved scopes (turning Workspace access on when any work). Returns them.
     */
    public Set<String> check(String tenant, String asEmail, String by) {
        Set<String> ok = new TreeSet<>();
        for (String scope : GoogleLending.GOOGLE_SCOPES.values()) {
            try {
                fetch(asEmail, Set.of(scope));
                ok.add(scope);
            } catch (Refused e) {
                if ("cannot_sign".equals(e.reason) || "google_unreachable".equals(e.reason)) {
                    throw e;
                }
            }
        }
        jdbc.sql("UPDATE tenant SET google_workspace_scopes = ?, google_workspace_checked_at = now() WHERE slug = ?")
                .param(ok.toArray(String[]::new)).param(tenant).update();
        log.info("google_workspace tenant={} action=check approved={} by={}", tenant, ok.size(), by);
        return ok;
    }

    public void turnOff(String tenant, String by) {
        jdbc.sql("UPDATE tenant SET google_workspace_scopes = '{}', google_workspace_checked_at = NULL WHERE slug = ?")
                .param(tenant).update();
        cache.clear();
        log.info("google_workspace tenant={} action=off by={}", tenant, by);
    }

    /** A token acting as the person, for these Google scopes, all of which the tenant's admin approved. */
    public GoogleSignIn.AccessToken lend(String tenant, String email, Set<String> scopes) {
        Set<String> approved = approved(tenant);
        for (String s : scopes) {
            if (!approved.contains(s)) {
                throw new Refused("scope_not_approved", "Your organisation's Google Workspace admin has not approved "
                        + "this for Zer0 yet (" + s + "). An admin can add it in the Google Admin console and press "
                        + "Check again on Zer0's Connections page.");
            }
        }
        return fetch(email, scopes);
    }

    // ---- Google ----

    private GoogleSignIn.AccessToken fetch(String subject, Set<String> scopes) {
        if (!configured()) {
            throw new Refused("not_configured", "Google Workspace access is not set up on this Zer0 server.");
        }
        String key = subject.toLowerCase(Locale.ROOT) + " " + String.join(" ", new TreeSet<>(scopes));
        Cached c = cache.get(key);
        Instant now = clock.instant();
        if (c != null && c.expiresAt().minus(MARGIN).isAfter(now)) {
            return new GoogleSignIn.AccessToken(c.token().value(),
                    Duration.between(now, c.expiresAt()).toSeconds(), c.token().scopes());
        }
        JsonObject claims = new JsonObject();
        claims.addProperty("iss", serviceAccount);
        claims.addProperty("sub", subject);
        claims.addProperty("scope", String.join(" ", new LinkedHashSet<>(scopes)));
        claims.addProperty("aud", tokenUri);
        claims.addProperty("iat", now.getEpochSecond());
        claims.addProperty("exp", now.plus(JWT_LIFETIME).getEpochSecond());
        String jwt = sign(GSON.toJson(claims));
        String form = "grant_type=" + URLEncoder.encode(JWT_BEARER, StandardCharsets.UTF_8) + "&assertion="
                + URLEncoder.encode(jwt, StandardCharsets.UTF_8);
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(tokenUri)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build());
        JsonObject reply = parse(r.body());
        if (r.statusCode() / 100 != 2 || reply == null || !reply.has("access_token")) {
            String error = reply != null && reply.has("error") ? reply.get("error").getAsString() : "HTTP "
                    + r.statusCode();
            throw new Refused("not_approved", "Google did not allow Zer0 to act as " + subject + " for "
                    + String.join(", ", scopes) + " (" + error.replaceAll("[^A-Za-z0-9_ .-]", "") + "). The Workspace "
                    + "admin approves Zer0's client ID " + clientId + " in the Google Admin console.");
        }
        long seconds = reply.has("expires_in") ? reply.get("expires_in").getAsLong() : 3600;
        GoogleSignIn.AccessToken token = new GoogleSignIn.AccessToken(reply.get("access_token").getAsString(), seconds,
                scopes);
        cache.put(key, new Cached(token, now.plusSeconds(seconds)));
        return token;
    }

    /** Google signs the claims as the delegation account (IAM Credentials signJwt), as Zer0's runtime account. */
    private String sign(String claimsJson) {
        HttpResponse<String> meta = send(HttpRequest.newBuilder(URI.create(metadataTokenUrl))
                .timeout(Duration.ofSeconds(5)).header("Metadata-Flavor", "Google").GET().build());
        JsonObject m = parse(meta.body());
        if (meta.statusCode() != 200 || m == null || !m.has("access_token")) {
            throw new Refused("cannot_sign", "Zer0 has no Google runtime credentials to sign with.");
        }
        JsonObject body = new JsonObject();
        body.addProperty("payload", claimsJson);
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(iamBase + "/v1/projects/-/serviceAccounts/"
                        + URLEncoder.encode(serviceAccount, StandardCharsets.UTF_8) + ":signJwt"))
                .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + m.get("access_token").getAsString())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
                .build());
        JsonObject reply = parse(r.body());
        if (r.statusCode() != 200 || reply == null || !reply.has("signedJwt")) {
            log.warn("google_workspace signJwt refused: HTTP {}", r.statusCode());
            throw new Refused("cannot_sign", "Zer0 could not sign for its Workspace account (HTTP " + r.statusCode()
                    + "). Its runtime needs the Service Account Token Creator role on " + serviceAccount + ".");
        }
        return reply.get("signedJwt").getAsString();
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new Refused("google_unreachable", "Google could not be reached (" + e.getClass().getSimpleName()
                    + ").");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused("google_unreachable", "interrupted");
        }
    }

    private static JsonObject parse(String body) {
        try {
            return GSON.fromJson(body, JsonObject.class);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** For pages: the Google scope URLs to approve, comma-separated, as the Admin console wants them. */
    public static String scopeList() {
        return String.join(",", GoogleLending.GOOGLE_SCOPES.values());
    }

    static List<String> all() {
        return List.copyOf(GoogleLending.GOOGLE_SCOPES.values());
    }
}
