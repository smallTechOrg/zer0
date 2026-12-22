package com.zer0.connections;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.config.Zer0Properties;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The tenant's LinkedIn page connection held by Zer0 (spec/identity.md C.7, V18 {@code linkedin_connection}). The
 * tenant uses its own LinkedIn app: a tenant admin stores its client ID and secret, a page admin connects through
 * LinkedIn OAuth (authorization code), and the admin chooses which company page agents post as. The client secret,
 * access token and refresh token are stored encrypted with AES-256-GCM (associated data
 * {@code linkedin_connection:<tenant>:<field>}). Lending refreshes the access token when it is within a day of expiry
 * and a refresh token is held. Every change writes one audit line
 * {@code connection_change tenant provider=linkedin before after by}; never a secret or token.
 */
@Component
public class LinkedInConnections {

    private static final Logger log = LoggerFactory.getLogger(LinkedInConnections.class);
    public static final String CALLBACK = "/admin/connections/linkedin/callback";
    private static final int IV_BYTES = 12;
    private static final byte VERSION = 1;
    private static final int MAX_SECRET = 512;
    private static final String URN_PREFIX = "urn:li:organization:";

    /** A connection as the page sees it (no secret, no token). */
    public record Connection(String tenant, String clientId, String appSavedByEmail, OffsetDateTime appSavedAt,
            OffsetDateTime accessExpiresAt, boolean hasRefresh, OffsetDateTime refreshExpiresAt,
            String organizationUrn, String organizationName, String connectedByEmail, OffsetDateTime connectedAt,
            OffsetDateTime lastUsedAt) {

        public boolean connected() {
            return accessExpiresAt != null;
        }

        /** When the connection stops working unless someone reconnects: the refresh token's end, else the access token's. */
        public Optional<Instant> endsAt() {
            if (!connected()) {
                return Optional.empty();
            }
            if (hasRefresh) {
                return Optional.of((refreshExpiresAt != null && refreshExpiresAt.isAfter(accessExpiresAt)
                        ? refreshExpiresAt : accessExpiresAt).toInstant());
            }
            return Optional.of(accessExpiresAt.toInstant());
        }

        /** {@code ok}, {@code reconnect_soon} (within 7 days of the end) or {@code expired}. */
        public String status(Instant now) {
            Optional<Instant> end = endsAt();
            if (end.isEmpty()) {
                return "not_connected";
            }
            if (!end.get().isAfter(now)) {
                return "expired";
            }
            return end.get().minus(LinkedInLending.WARN_WITHIN).isAfter(now) ? "ok" : "reconnect_soon";
        }
    }

    /** A company page the person administers. */
    public record Organization(String urn, String name) {
        public String id() {
            return urn.substring(URN_PREFIX.length());
        }
    }

    /** A lent token, its LinkedIn expiry and the chosen page. */
    public record Lent(String token, Instant expiresAt, String organizationUrn, String organizationName) {}

    /** The outcome of an admin action. */
    public enum Result { DONE, EMPTY, BAD_INPUT, NO_APP, REJECTED, UNREACHABLE, UNKNOWN_PAGE }

    /** The outcome of the OAuth callback and how many pages the person administers (one is chosen at once). */
    public record Connected(Result result, int pages) {}

    /** Why lending failed: {@code not_connected}, {@code no_page}, {@code expired} or {@code linkedin_unreachable}. */
    public static final class LendRefused extends RuntimeException {
        public final String reason;

        LendRefused(String reason, String message) {
            super(message, null, false, false);
            this.reason = reason;
        }
    }

    /** LinkedIn refused ({@code rejected}) or could not be reached. */
    public static final class LinkedInException extends Exception {
        public final boolean rejected;

        LinkedInException(boolean rejected, String message) {
            super(message, null, false, false);
            this.rejected = rejected;
        }
    }

    private record Tokens(String access, Instant accessExpiresAt, String refresh, Instant refreshExpiresAt,
            String scope) {}

    private final JdbcClient jdbc;
    private final SecretKeySpec key;
    private final boolean enabled;
    private final String api;
    private final String oauth;
    private final String version;
    private final String issuer;
    private final HttpClient http;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public LinkedInConnections(JdbcClient jdbc, Zer0Properties props,
            @Value("${zer0.linkedin.connections-key:}") String key,
            @Value("${zer0.linkedin.api-url:https://api.linkedin.com}") String apiUrl,
            @Value("${zer0.linkedin.oauth-url:https://www.linkedin.com}") String oauthUrl,
            @Value("${zer0.linkedin.version:202511}") String version,
            @Value("${zer0.linkedin.enabled:false}") boolean enabled) {
        this(jdbc, key, apiUrl, oauthUrl, version, props.identity().issuer(),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(), Clock.systemUTC(), enabled);
    }

    LinkedInConnections(JdbcClient jdbc, String key, String apiUrl, String oauthUrl, String version, String issuer,
            HttpClient http, Clock clock, boolean enabled) {
        this.jdbc = jdbc;
        this.enabled = enabled;
        this.key = parse(key);
        this.api = base(apiUrl, "https://api.linkedin.com");
        this.oauth = base(oauthUrl, "https://www.linkedin.com");
        this.version = version == null || version.isBlank() ? "202511" : version.strip();
        this.issuer = issuer;
        this.http = http;
        this.clock = clock;
    }

    private static String base(String url, String fallback) {
        return (url == null || url.isBlank() ? fallback : url.strip()).replaceAll("/+$", "");
    }

    private static SecretKeySpec parse(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(key.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("ZER0_LINKEDIN_CONNECTIONS_KEY is not base64");
        }
        if (raw.length != 32) {
            throw new IllegalStateException("ZER0_LINKEDIN_CONNECTIONS_KEY must be 32 bytes (base64)");
        }
        return new SecretKeySpec(raw, "AES");
    }

    /**
     * Whether LinkedIn page lending is switched on (ZER0_LINKEDIN_ENABLED, default off: C.7 is dormant). When off,
     * the admin section and routes are gone, linkedin is not a link target and the token exchange refuses it.
     */
    public boolean enabled() {
        return enabled;
    }

    /** Whether LinkedIn can be connected: switched on and there is an encryption key. */
    public boolean configured() {
        return enabled && key != null;
    }

    /** The redirect URL the tenant's LinkedIn app must list, and that Zer0 sends. */
    public String redirectUri() {
        return issuer + CALLBACK;
    }

    public Instant now() {
        return clock.instant();
    }

    public Optional<Connection> find(String tenant) {
        return jdbc.sql("""
                SELECT l.tenant, l.client_id, a.email, l.app_saved_at, l.access_expires_at,
                    l.refresh_token_enc IS NOT NULL, l.refresh_expires_at, l.organization_urn, l.organization_name,
                    c.email, l.connected_at, l.last_used_at
                FROM linkedin_connection l LEFT JOIN app_user a ON a.id = l.app_saved_by
                    LEFT JOIN app_user c ON c.id = l.connected_by WHERE l.tenant = ?""")
                .param(tenant)
                .query((rs, i) -> new Connection(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getObject(4, OffsetDateTime.class), rs.getObject(5, OffsetDateTime.class), rs.getBoolean(6),
                        rs.getObject(7, OffsetDateTime.class), rs.getString(8), rs.getString(9), rs.getString(10),
                        rs.getObject(11, OffsetDateTime.class), rs.getObject(12, OffsetDateTime.class)))
                .optional();
    }

    /**
     * Stores (or replaces) the tenant's LinkedIn app. Tokens and the chosen page belong to the app, so replacing it
     * drops them: a page admin connects again.
     */
    public Result saveApp(String tenant, String clientId, String clientSecret, String by) {
        requireKey();
        String id = clientId == null ? "" : clientId.strip();
        String secret = clientSecret == null ? "" : clientSecret.strip();
        if (id.isEmpty() || secret.isEmpty()) {
            return Result.EMPTY;
        }
        if (!id.matches("[A-Za-z0-9_-]{1,100}") || secret.length() > MAX_SECRET || !secret.matches("[\\x21-\\x7e]+")) {
            log.warn("connection_change tenant={} provider=linkedin decision=deny reason=bad_app by={}", tenant, by);
            return Result.BAD_INPUT;
        }
        String before = find(tenant).map(LinkedInConnections::state).orElse("none");
        jdbc.sql("""
                INSERT INTO linkedin_connection (tenant, client_id, client_secret_enc, app_saved_by) VALUES (?, ?, ?, ?)
                ON CONFLICT (tenant) DO UPDATE SET client_id = EXCLUDED.client_id,
                    client_secret_enc = EXCLUDED.client_secret_enc, app_saved_by = EXCLUDED.app_saved_by,
                    app_saved_at = now(), access_token_enc = NULL, access_expires_at = NULL, refresh_token_enc = NULL,
                    refresh_expires_at = NULL, granted_scopes = NULL, connected_by = NULL, connected_at = NULL,
                    organization_urn = NULL, organization_name = NULL, last_used_at = NULL""")
                .param(tenant).param(id).param(encrypt(secret, tenant, "client_secret")).param(by).update();
        audit(tenant, before, "linkedin-app@" + id, by);
        return Result.DONE;
    }

    /** LinkedIn's authorization URL for the tenant's app; empty when no app is stored. */
    public Optional<String> authorizeUrl(String tenant, String state) {
        return find(tenant).map(c -> oauth + "/oauth/v2/authorization?response_type=code&client_id=" + enc(c.clientId())
                + "&redirect_uri=" + enc(redirectUri()) + "&state=" + enc(state) + "&scope="
                + enc(LinkedInLending.OAUTH_SCOPES));
    }

    /**
     * The OAuth callback: trades the code for tokens with the tenant's app and stores them. When the person
     * administers exactly one page it is chosen at once; otherwise the admin chooses on the page.
     */
    public Connected connect(String tenant, String code, String by) {
        requireKey();
        record App(String clientId, byte[] secret) {}
        Optional<App> app = jdbc.sql("SELECT client_id, client_secret_enc FROM linkedin_connection WHERE tenant = ?")
                .param(tenant).query((rs, i) -> new App(rs.getString(1), rs.getBytes(2))).optional();
        if (app.isEmpty()) {
            return new Connected(Result.NO_APP, 0);
        }
        String before = find(tenant).map(LinkedInConnections::state).orElse("none");
        Tokens t;
        try {
            Map<String, String> form = new LinkedHashMap<>();
            form.put("grant_type", "authorization_code");
            form.put("code", code);
            form.put("redirect_uri", redirectUri());
            form.put("client_id", app.get().clientId());
            form.put("client_secret", decrypt(app.get().secret(), tenant, "client_secret"));
            t = tokens(form);
        } catch (LinkedInException e) {
            log.warn("connection_change tenant={} provider=linkedin decision=deny reason={} by={}", tenant,
                    e.rejected ? "code_rejected" : "linkedin_unreachable", by);
            return new Connected(e.rejected ? Result.REJECTED : Result.UNREACHABLE, 0);
        }
        jdbc.sql("""
                UPDATE linkedin_connection SET access_token_enc = ?, access_expires_at = ?, refresh_token_enc = ?,
                    refresh_expires_at = ?, granted_scopes = ?, connected_by = ?, connected_at = now(),
                    organization_urn = NULL, organization_name = NULL, last_used_at = NULL WHERE tenant = ?""")
                .param(encrypt(t.access(), tenant, "access_token")).param(utc(t.accessExpiresAt()))
                .param(t.refresh() == null ? null : encrypt(t.refresh(), tenant, "refresh_token"))
                .param(utc(t.refreshExpiresAt())).param(t.scope()).param(by).param(tenant).update();
        audit(tenant, before, "linkedin@no-page", by);
        List<Organization> pages;
        try {
            pages = organizations(tenant);
        } catch (LinkedInException e) {
            return new Connected(Result.DONE, -1);
        }
        if (pages.size() == 1) {
            setPage(tenant, pages.get(0), by);
        }
        return new Connected(Result.DONE, pages.size());
    }

    /** The company pages the connected person administers, with their names (asks LinkedIn). */
    public List<Organization> organizations(String tenant) throws LinkedInException {
        String token = jdbc.sql("SELECT access_token_enc FROM linkedin_connection WHERE tenant = ? "
                + "AND access_token_enc IS NOT NULL").param(tenant).query((rs, i) -> rs.getBytes(1)).optional()
                .map(b -> decrypt(b, tenant, "access_token"))
                .orElseThrow(() -> new LinkedInException(true, "not connected"));
        JsonObject acls = get(api + "/rest/organizationAcls?q=roleAssignee&role=ADMINISTRATOR&state=APPROVED", token);
        List<String> urns = new ArrayList<>();
        JsonElement elements = acls.get("elements");
        if (elements != null && elements.isJsonArray()) {
            for (JsonElement e : elements.getAsJsonArray()) {
                if (!e.isJsonObject()) {
                    continue;
                }
                String urn = str(e.getAsJsonObject(), "organization");
                if (urn == null) {
                    urn = str(e.getAsJsonObject(), "organizationTarget");
                }
                if (urn != null && urn.matches("urn:li:organization:[0-9]{1,20}") && !urns.contains(urn)) {
                    urns.add(urn);
                }
            }
        }
        List<Organization> out = new ArrayList<>();
        for (String urn : urns) {
            String name;
            try {
                name = str(get(api + "/rest/organizations/" + urn.substring(URN_PREFIX.length()), token),
                        "localizedName");
            } catch (LinkedInException e) {
                if (!e.rejected) {
                    throw e;
                }
                name = null;
            }
            out.add(new Organization(urn, name));
        }
        return out;
    }

    /** Chooses the page agents post as; it must be one the connected person administers. */
    public Result choose(String tenant, String organizationId, String by) {
        if (organizationId == null || !organizationId.matches("[0-9]{1,20}")) {
            return Result.UNKNOWN_PAGE;
        }
        List<Organization> pages;
        try {
            pages = organizations(tenant);
        } catch (LinkedInException e) {
            return e.rejected ? Result.REJECTED : Result.UNREACHABLE;
        }
        Optional<Organization> page = pages.stream().filter(p -> p.id().equals(organizationId)).findFirst();
        if (page.isEmpty()) {
            log.warn("connection_change tenant={} provider=linkedin decision=deny reason=unknown_page by={}", tenant,
                    by);
            return Result.UNKNOWN_PAGE;
        }
        setPage(tenant, page.get(), by);
        return Result.DONE;
    }

    private void setPage(String tenant, Organization page, String by) {
        String before = find(tenant).map(LinkedInConnections::state).orElse("none");
        jdbc.sql("UPDATE linkedin_connection SET organization_urn = ?, organization_name = ? WHERE tenant = ?")
                .param(page.urn()).param(page.name()).param(tenant).update();
        audit(tenant, before, "linkedin@" + page.urn(), by);
    }

    /** Removes the tenant's LinkedIn app and connection; false when there was none. */
    public boolean disconnect(String tenant, String by) {
        Optional<Connection> before = find(tenant);
        if (before.isEmpty()) {
            return false;
        }
        jdbc.sql("DELETE FROM linkedin_connection WHERE tenant = ?").param(tenant).update();
        audit(tenant, state(before.get()), "none", by);
        return true;
    }

    /**
     * The tenant's access token for an agent, refreshed first when it is within a day of expiry and a refresh token
     * is held. Refuses when nothing is connected, no page is chosen, the token has expired, or LinkedIn cannot be
     * reached to refresh a token that has already expired.
     */
    public Lent lend(String tenant, String connectionsUrl) {
        String notConnected = "LinkedIn is not connected for " + tenant + ". Ask a Zer0 admin to connect it at "
                + connectionsUrl + ".";
        if (!configured()) {
            throw new LendRefused("not_connected", notConnected);
        }
        record Row(String clientId, byte[] secret, byte[] access, OffsetDateTime accessExp, byte[] refresh,
                OffsetDateTime refreshExp, String urn, String name) {}
        Row row = jdbc.sql("""
                SELECT client_id, client_secret_enc, access_token_enc, access_expires_at, refresh_token_enc,
                    refresh_expires_at, organization_urn, organization_name
                FROM linkedin_connection WHERE tenant = ? FOR UPDATE""").param(tenant)
                .query((rs, i) -> new Row(rs.getString(1), rs.getBytes(2), rs.getBytes(3),
                        rs.getObject(4, OffsetDateTime.class), rs.getBytes(5), rs.getObject(6, OffsetDateTime.class),
                        rs.getString(7), rs.getString(8)))
                .optional().filter(r -> r.access() != null && r.accessExp() != null)
                .orElseThrow(() -> new LendRefused("not_connected", notConnected));
        if (row.urn() == null) {
            throw new LendRefused("no_page", "No LinkedIn page is chosen for " + tenant
                    + ". Ask a Zer0 admin to choose one at " + connectionsUrl + ".");
        }
        String expired = "The LinkedIn connection expired; reconnect it in Zer0 at " + connectionsUrl + ".";
        Instant now = clock.instant();
        String token;
        Instant accessExp = row.accessExp().toInstant();
        try {
            token = decrypt(row.access(), tenant, "access_token");
        } catch (IllegalStateException e) {
            throw new LendRefused("not_connected", notConnected);
        }
        boolean refreshable = row.refresh() != null
                && (row.refreshExp() == null || row.refreshExp().toInstant().isAfter(now));
        if (refreshable && accessExp.minus(LinkedInLending.REFRESH_WITHIN).isBefore(now)) {
            try {
                Map<String, String> form = new LinkedHashMap<>();
                form.put("grant_type", "refresh_token");
                form.put("refresh_token", decrypt(row.refresh(), tenant, "refresh_token"));
                form.put("client_id", row.clientId());
                form.put("client_secret", decrypt(row.secret(), tenant, "client_secret"));
                Tokens t = tokens(form);
                String refresh = t.refresh() != null ? t.refresh() : decrypt(row.refresh(), tenant, "refresh_token");
                Instant refreshExp = t.refresh() != null ? t.refreshExpiresAt()
                        : row.refreshExp() == null ? null : row.refreshExp().toInstant();
                jdbc.sql("""
                        UPDATE linkedin_connection SET access_token_enc = ?, access_expires_at = ?,
                            refresh_token_enc = ?, refresh_expires_at = ? WHERE tenant = ?""")
                        .param(encrypt(t.access(), tenant, "access_token")).param(utc(t.accessExpiresAt()))
                        .param(encrypt(refresh, tenant, "refresh_token")).param(utc(refreshExp)).param(tenant)
                        .update();
                log.info("linkedin_refresh tenant={} decision=allow", tenant);
                token = t.access();
                accessExp = t.accessExpiresAt();
            } catch (LinkedInException e) {
                log.warn("linkedin_refresh tenant={} decision=deny reason={}", tenant,
                        e.rejected ? "refresh_rejected" : "linkedin_unreachable");
                if (e.rejected) {
                    // The refresh token is dead: forget it, so the page shows when the connection really ends.
                    jdbc.sql("UPDATE linkedin_connection SET refresh_token_enc = NULL, refresh_expires_at = NULL "
                            + "WHERE tenant = ?").param(tenant).update();
                } else if (!accessExp.isAfter(now)) {
                    throw new LendRefused("linkedin_unreachable",
                            "LinkedIn could not be reached to refresh the connection. Try again in a minute.");
                }
            }
        }
        if (!accessExp.isAfter(now)) {
            throw new LendRefused("expired", expired);
        }
        jdbc.sql("UPDATE linkedin_connection SET last_used_at = now() WHERE tenant = ? AND "
                + "(last_used_at IS NULL OR last_used_at < now() - interval '5 minutes')").param(tenant).update();
        return new Lent(token, accessExp, row.urn(), row.name());
    }

    // ---- LinkedIn calls ----

    /** POSTs to LinkedIn's token endpoint (form-encoded) and reads the tokens. */
    private Tokens tokens(Map<String, String> form) throws LinkedInException {
        String body = form.entrySet().stream().map(e -> enc(e.getKey()) + "=" + enc(e.getValue()))
                .collect(Collectors.joining("&"));
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(oauth + "/oauth/v2/accessToken"))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)), "accessToken");
        try {
            JsonObject o = JsonParser.parseString(r.body()).getAsJsonObject();
            String access = str(o, "access_token");
            if (access == null) {
                throw new LinkedInException(false, "no access_token");
            }
            Instant now = clock.instant();
            long expiresIn = num(o, "expires_in", 0);
            String refresh = str(o, "refresh_token");
            long refreshIn = num(o, "refresh_token_expires_in", 0);
            return new Tokens(access, now.plusSeconds(expiresIn), refresh,
                    refresh == null || refreshIn <= 0 ? null : now.plusSeconds(refreshIn), str(o, "scope"));
        } catch (IllegalStateException | com.google.gson.JsonParseException e) {
            throw new LinkedInException(false, "unreadable token answer");
        }
    }

    private JsonObject get(String url, String token) throws LinkedInException {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + token)
                .header("LinkedIn-Version", version).header("X-Restli-Protocol-Version", "2.0.0")
                .header("Accept", "application/json").GET(), "rest");
        try {
            return JsonParser.parseString(r.body()).getAsJsonObject();
        } catch (IllegalStateException | com.google.gson.JsonParseException e) {
            throw new LinkedInException(false, "unreadable answer");
        }
    }

    private HttpResponse<String> send(HttpRequest.Builder b, String what) throws LinkedInException {
        HttpResponse<String> r;
        try {
            r = http.send(b.header("User-Agent", "zer0").timeout(Duration.ofSeconds(20)).build(),
                    HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new LinkedInException(false, "unreachable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LinkedInException(false, "interrupted");
        }
        int status = r.statusCode();
        if (status == 400 || status == 401 || status == 403 || status == 404) {
            log.warn("linkedin_call refused: {} status={}", what, status);
            throw new LinkedInException(true, "LinkedIn refused (" + status + ")");
        }
        if (status / 100 != 2) {
            log.warn("linkedin_call failed: {} status={}", what, status);
            throw new LinkedInException(false, "LinkedIn failed (" + status + ")");
        }
        return r;
    }

    // ---- helpers ----

    private void requireKey() {
        if (!configured()) {
            throw new IllegalStateException("LinkedIn connections are not set up (no key)");
        }
    }

    private static OffsetDateTime utc(Instant i) {
        return i == null ? null : i.atOffset(ZoneOffset.UTC);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String str(JsonObject o, String name) {
        JsonElement e = o.get(name);
        return e == null || !e.isJsonPrimitive() || e.getAsString().isBlank() ? null : e.getAsString();
    }

    private static long num(JsonObject o, String name, long fallback) {
        JsonElement e = o.get(name);
        try {
            return e == null || !e.isJsonPrimitive() ? fallback : e.getAsLong();
        } catch (NumberFormatException x) {
            return fallback;
        }
    }

    private static String state(Connection c) {
        if (!c.connected()) {
            return "linkedin-app@" + c.clientId();
        }
        return "linkedin@" + (c.organizationUrn() == null ? "no-page" : c.organizationUrn());
    }

    private static void audit(String tenant, String before, String after, String by) {
        log.info("connection_change tenant={} provider=linkedin before={} after={} by={}", tenant, before, after, by);
    }

    byte[] encrypt(String plain, String tenant, String field) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            c.updateAAD(aad(tenant, field));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(1 + IV_BYTES + ct.length).put(VERSION).put(iv).put(ct).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("could not encrypt", e);
        }
    }

    String decrypt(byte[] blob, String tenant, String field) {
        try {
            if (blob.length < 1 + IV_BYTES + 16 || blob[0] != VERSION) {
                throw new IllegalStateException("unknown format");
            }
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, blob, 1, IV_BYTES));
            c.updateAAD(aad(tenant, field));
            return new String(c.doFinal(blob, 1 + IV_BYTES, blob.length - 1 - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("could not decrypt the LinkedIn connection", e);
        }
    }

    private static byte[] aad(String tenant, String field) {
        return ("linkedin_connection:" + tenant + ":" + field).getBytes(StandardCharsets.UTF_8);
    }
}
