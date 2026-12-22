package com.zer0.connections;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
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
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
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
 * The tenant's Figma connection held by Zer0 (spec/identity.md C.6, V17 {@code figma_connection}): a Figma personal
 * access token a tenant admin pastes on the connections page. Zer0 checks it with Figma ({@code GET /v1/me}) before
 * storing it, stores it encrypted with AES-256-GCM (associated data {@code figma_connection:<tenant>}), and lends it
 * through the token exchange, re-checking it with Figma at most every 10 minutes per tenant. Every change writes one
 * audit line {@code connection_change tenant provider=figma before after by}; never the token.
 */
@Component
public class FigmaConnections {

    private static final Logger log = LoggerFactory.getLogger(FigmaConnections.class);
    private static final int IV_BYTES = 12;
    private static final byte VERSION = 1;
    private static final int MAX_TOKEN = 512;
    static final Duration RECHECK = Duration.ofMinutes(10);

    /** A connection as the page and the token exchange see it (no token). */
    public record Connection(String tenant, String account, String connectedByEmail, OffsetDateTime connectedAt,
            OffsetDateTime lastUsedAt) {}

    /** A lent token and the Figma account it belongs to (null when unknown). */
    public record Lent(String token, String account) {}

    /** The outcome of storing a token. */
    public enum Saved { DONE, EMPTY, REJECTED, UNREACHABLE }

    /** Why lending failed: {@code not_connected}, {@code token_rejected} or {@code figma_unreachable}. */
    public static final class LendRefused extends RuntimeException {
        public final String reason;

        LendRefused(String reason, String message) {
            super(message, null, false, false);
            this.reason = reason;
        }
    }

    /** What Figma says about a token: accepted (with the account), rejected, or not reachable. */
    private record Check(Saved result, String account) {}

    private final JdbcClient jdbc;
    private final SecretKeySpec key;
    private final String api;
    private final HttpClient http;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    /** tenant → when Figma last accepted the stored token. Cleared on every change. */
    private final Map<String, Instant> checked = new ConcurrentHashMap<>();

    @Autowired
    public FigmaConnections(JdbcClient jdbc, @Value("${zer0.figma.connections-key:}") String key,
            @Value("${zer0.figma.api-url:https://api.figma.com}") String apiUrl) {
        this(jdbc, key, apiUrl, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
                Clock.systemUTC());
    }

    FigmaConnections(JdbcClient jdbc, String key, String apiUrl, HttpClient http, Clock clock) {
        this.jdbc = jdbc;
        this.key = parse(key);
        this.api = (apiUrl == null || apiUrl.isBlank() ? "https://api.figma.com" : apiUrl.strip())
                .replaceAll("/+$", "");
        this.http = http;
        this.clock = clock;
    }

    private static SecretKeySpec parse(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(key.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("ZER0_FIGMA_CONNECTIONS_KEY is not base64");
        }
        if (raw.length != 32) {
            throw new IllegalStateException("ZER0_FIGMA_CONNECTIONS_KEY must be 32 bytes (base64)");
        }
        return new SecretKeySpec(raw, "AES");
    }

    /** Whether Figma can be connected: there is an encryption key. */
    public boolean configured() {
        return key != null;
    }

    public Optional<Connection> find(String tenant) {
        return jdbc.sql("""
                SELECT f.tenant, f.figma_account, u.email, f.connected_at, f.last_used_at
                FROM figma_connection f LEFT JOIN app_user u ON u.id = f.connected_by WHERE f.tenant = ?""")
                .param(tenant)
                .query((rs, i) -> new Connection(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getObject(4, OffsetDateTime.class), rs.getObject(5, OffsetDateTime.class)))
                .optional();
    }

    /** Checks the token with Figma and stores (or replaces) it. Nothing changes unless Figma accepts it. */
    public Saved save(String tenant, String token, String by) {
        if (!configured()) {
            throw new IllegalStateException("Figma connections are not set up (no key)");
        }
        String t = token == null ? "" : token.strip();
        if (t.isEmpty()) {
            return Saved.EMPTY;
        }
        if (t.length() > MAX_TOKEN || !t.matches("[\\x21-\\x7e]+")) {
            log.warn("connection_change tenant={} provider=figma decision=deny reason=bad_token by={}", tenant, by);
            return Saved.REJECTED;
        }
        Check c = check(t);
        if (c.result() != Saved.DONE) {
            log.warn("connection_change tenant={} provider=figma decision=deny reason={} by={}", tenant,
                    c.result().name().toLowerCase(java.util.Locale.ROOT), by);
            return c.result();
        }
        String before = find(tenant).map(FigmaConnections::state).orElse("none");
        jdbc.sql("""
                INSERT INTO figma_connection (tenant, token_enc, figma_account, connected_by) VALUES (?, ?, ?, ?)
                ON CONFLICT (tenant) DO UPDATE SET token_enc = EXCLUDED.token_enc,
                    figma_account = EXCLUDED.figma_account, connected_by = EXCLUDED.connected_by,
                    connected_at = now(), last_used_at = NULL""")
                .param(tenant).param(encrypt(t, tenant)).param(c.account()).param(by).update();
        checked.put(tenant, clock.instant());
        audit(tenant, before, "figma@" + c.account(), by);
        return Saved.DONE;
    }

    /** Removes the tenant's connection; false when there was none. */
    public boolean disconnect(String tenant, String by) {
        Optional<Connection> before = find(tenant);
        checked.remove(tenant);
        if (before.isEmpty()) {
            return false;
        }
        jdbc.sql("DELETE FROM figma_connection WHERE tenant = ?").param(tenant).update();
        audit(tenant, state(before.get()), "none", by);
        return true;
    }

    /**
     * The tenant's token for an agent. Refuses when there is no connection, when Figma no longer accepts the token
     * ({@code token_rejected}), or when Figma cannot be reached to re-check it ({@code figma_unreachable}). The
     * token is re-checked at most every 10 minutes.
     */
    public Lent lend(String tenant, String connectionsUrl) {
        String notConnected = "Figma is not connected for " + tenant + ". Ask a Zer0 admin to connect it at "
                + connectionsUrl + ".";
        if (!configured()) {
            throw new LendRefused("not_connected", notConnected);
        }
        record Row(byte[] enc, String account) {}
        Row row = jdbc.sql("SELECT token_enc, figma_account FROM figma_connection WHERE tenant = ?").param(tenant)
                .query((rs, i) -> new Row(rs.getBytes(1), rs.getString(2))).optional()
                .orElseThrow(() -> new LendRefused("not_connected", notConnected));
        String token;
        try {
            token = decrypt(row.enc(), tenant);
        } catch (IllegalStateException e) {
            throw new LendRefused("not_connected", notConnected);
        }
        Instant last = checked.get(tenant);
        if (last == null || !last.plus(RECHECK).isAfter(clock.instant())) {
            Check c = check(token);
            if (c.result() == Saved.UNREACHABLE) {
                throw new LendRefused("figma_unreachable", "Figma could not be reached. Try again in a minute.");
            }
            if (c.result() != Saved.DONE) {
                checked.remove(tenant);
                throw new LendRefused("token_rejected", "Figma no longer accepts the token stored for " + tenant
                        + ". Ask a Zer0 admin to replace it at " + connectionsUrl + ".");
            }
            checked.put(tenant, clock.instant());
        }
        jdbc.sql("UPDATE figma_connection SET last_used_at = now() WHERE tenant = ? AND "
                + "(last_used_at IS NULL OR last_used_at < now() - interval '5 minutes')").param(tenant).update();
        return new Lent(token, row.account());
    }

    /** Forgets when tokens were last checked, so the next lend asks Figma again (tests). */
    void forgetChecks() {
        checked.clear();
    }

    /** Asks Figma who the token belongs to. */
    private Check check(String token) {
        HttpResponse<String> r;
        try {
            r = http.send(HttpRequest.newBuilder(URI.create(api + "/v1/me")).header("X-Figma-Token", token)
                    .header("Accept", "application/json").header("User-Agent", "zer0").timeout(Duration.ofSeconds(20))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            return new Check(Saved.UNREACHABLE, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Check(Saved.UNREACHABLE, null);
        }
        int status = r.statusCode();
        if (status == 400 || status == 401 || status == 403 || status == 404) {
            return new Check(Saved.REJECTED, null);
        }
        if (status / 100 != 2) {
            log.warn("figma_call failed: me status={}", status);
            return new Check(Saved.UNREACHABLE, null);
        }
        try {
            JsonObject o = JsonParser.parseString(r.body()).getAsJsonObject();
            String account = str(o, "email");
            return new Check(Saved.DONE, account != null ? account : str(o, "handle"));
        } catch (RuntimeException e) {
            return new Check(Saved.DONE, null);
        }
    }

    private static String str(JsonObject o, String name) {
        JsonElement e = o.get(name);
        return e == null || !e.isJsonPrimitive() || e.getAsString().isBlank() ? null : e.getAsString();
    }

    private static String state(Connection c) {
        return "figma@" + c.account();
    }

    private static void audit(String tenant, String before, String after, String by) {
        log.info("connection_change tenant={} provider=figma before={} after={} by={}", tenant, before, after, by);
    }

    byte[] encrypt(String plain, String tenant) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            c.updateAAD(aad(tenant));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(1 + IV_BYTES + ct.length).put(VERSION).put(iv).put(ct).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("could not encrypt", e);
        }
    }

    String decrypt(byte[] blob, String tenant) {
        try {
            if (blob.length < 1 + IV_BYTES + 16 || blob[0] != VERSION) {
                throw new IllegalStateException("unknown format");
            }
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, blob, 1, IV_BYTES));
            c.updateAAD(aad(tenant));
            return new String(c.doFinal(blob, 1 + IV_BYTES, blob.length - 1 - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("could not decrypt the Figma connection", e);
        }
    }

    private static byte[] aad(String tenant) {
        return ("figma_connection:" + tenant).getBytes(StandardCharsets.UTF_8);
    }
}
