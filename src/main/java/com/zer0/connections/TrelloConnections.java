package com.zer0.connections;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The tenant's Trello connection (SMA-219, V19 columns of {@code tenant_connection}): a Power-Up API key and a token a
 * tenant admin pasted on the connections page. Zer0 checks them with Trello, stores both as one JSON blob encrypted
 * by {@link ConnectionSecrets} (associated data {@code tenant_connection:trello:<tenant>}), and lends them to agents.
 * Before lending, a check older than 10 minutes is redone; when Trello refuses (401) the connection is marked broken
 * and every borrow is refused until an admin reconnects. Audit lines as {@link Connections}; never a key or token.
 */
@Component
public class TrelloConnections {

    private static final Logger log = LoggerFactory.getLogger(TrelloConnections.class);
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9]{16,64}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9]{32,256}");

    /** The connection as pages see it (no secret). */
    public record Status(String tenant, String memberId, String username, String connectedByEmail,
            OffsetDateTime connectedAt, OffsetDateTime tokenExpiresAt, OffsetDateTime verifiedAt,
            String brokenReason, OffsetDateTime brokenAt) {

        public boolean broken() {
            return brokenReason != null;
        }
    }

    /** What an agent borrows: the API key, the token, and the Trello username they belong to. */
    public record Lent(String key, String token, String username) {}

    /** Connecting failed; the message is plain and safe to show (never the key or token). */
    public static final class ConnectRefused extends RuntimeException {
        ConnectRefused(String message) {
            super(message, null, false, false);
        }
    }

    /** Lending failed. {@code temporary}: Trello could not be asked; try again later. */
    public static final class LendRefused extends RuntimeException {
        public final String reason;
        public final boolean temporary;

        LendRefused(String reason, boolean temporary, String message) {
            super(message, null, false, false);
            this.reason = reason;
            this.temporary = temporary;
        }
    }

    private final JdbcClient jdbc;
    private final Connections connections;
    private final ConnectionSecrets secrets;
    private final TrelloApi trello;

    public TrelloConnections(JdbcClient jdbc, Connections connections, ConnectionSecrets secrets, TrelloApi trello) {
        this.jdbc = jdbc;
        this.connections = connections;
        this.secrets = secrets;
        this.trello = trello;
    }

    /** Whether tenants can connect Trello: there is an encryption key. */
    public boolean configured() {
        return secrets.configured();
    }

    public Optional<Status> find(String tenant) {
        return jdbc.sql("""
                SELECT c.tenant, c.external_id, c.account_login, u.email, c.connected_at, c.token_expires_at,
                    c.verified_at, c.broken_reason, c.broken_at
                FROM tenant_connection c LEFT JOIN app_user u ON u.id = c.connected_by
                WHERE c.tenant = ? AND c.provider = ?""")
                .param(tenant).param(Connections.TRELLO)
                .query((rs, i) -> new Status(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getObject(5, OffsetDateTime.class), rs.getObject(6, OffsetDateTime.class),
                        rs.getObject(7, OffsetDateTime.class), rs.getString(8), rs.getObject(9, OffsetDateTime.class)))
                .optional();
    }

    /**
     * Checks the key and token with Trello and stores them (replacing any earlier connection, broken or not). Refused
     * with Trello's own reason when Trello does not accept them.
     */
    public Status connect(String tenant, String key, String token, String by) {
        if (!configured()) {
            throw new ConnectRefused("Trello connections are not set up on this server.");
        }
        String k = key == null ? "" : key.strip();
        String t = token == null ? "" : token.strip();
        if (!KEY.matcher(k).matches()) {
            throw new ConnectRefused("That is not a Trello API key. Copy the API key of your Power-Up (letters and "
                    + "digits only).");
        }
        if (!TOKEN.matcher(t).matches()) {
            throw new ConnectRefused("That is not a Trello token. Use the link below to get one, then paste it "
                    + "(letters and digits only).");
        }
        TrelloApi.Member member;
        Optional<Instant> expires;
        try {
            member = trello.me(k, t);
            expires = trello.tokenExpiry(k, t);
        } catch (TrelloApi.Refused e) {
            log.warn("connection_change tenant={} provider=trello decision=deny reason=trello_refused by={}", tenant,
                    by);
            throw new ConnectRefused("Trello refused the key and token: " + e.reason + ".");
        } catch (TrelloApi.Unavailable e) {
            throw new ConnectRefused(e.getMessage());
        }
        JsonObject secret = new JsonObject();
        secret.addProperty("key", k);
        secret.addProperty("token", t);
        byte[] enc = secrets.encrypt(secret.toString(), aad(tenant));
        Optional<Connections.Connection> before = connections.find(tenant, Connections.TRELLO);
        jdbc.sql("""
                INSERT INTO tenant_connection (tenant, provider, external_id, account_login, connected_by, secret_enc,
                    token_expires_at, verified_at, broken_reason, broken_at)
                VALUES (?, ?, ?, ?, ?, ?, CAST(? AS timestamptz), now(), NULL, NULL)
                ON CONFLICT (tenant, provider) DO UPDATE SET external_id = EXCLUDED.external_id,
                    account_login = EXCLUDED.account_login, connected_by = EXCLUDED.connected_by,
                    connected_at = now(), secret_enc = EXCLUDED.secret_enc,
                    token_expires_at = EXCLUDED.token_expires_at, verified_at = now(), broken_reason = NULL,
                    broken_at = NULL""")
                .param(tenant).param(Connections.TRELLO).param(member.id()).param(member.username()).param(by)
                .param(enc).param(expires.map(i -> i.atOffset(ZoneOffset.UTC)).orElse(null)).update();
        Connections.audit(tenant, Connections.TRELLO, before.map(Connections::state).orElse("none"),
                Connections.TRELLO + ":" + member.id() + "@" + member.username(), by);
        return find(tenant).orElseThrow();
    }

    /** Removes the tenant's Trello connection; false when there was none. */
    public boolean disconnect(String tenant, String by) {
        return connections.disconnect(tenant, Connections.TRELLO, by);
    }

    /**
     * The key and token to lend. Refused when Trello is not connected or the connection is broken. When Zer0 last
     * checked them more than 10 minutes ago it asks Trello again first: a 401 marks the connection broken; any other
     * failure refuses for now (temporary) without changing anything.
     */
    public Lent lend(String tenant, String reconnectUrl) {
        if (!configured()) {
            throw new LendRefused("not_configured", false, "Trello connections are not set up in Zer0 yet.");
        }
        record Row(byte[] enc, String username, String broken, boolean stale, boolean expired) {}
        Row row = jdbc.sql("""
                SELECT secret_enc, account_login, broken_reason,
                    verified_at IS NULL OR verified_at < now() - interval '10 minutes',
                    token_expires_at IS NOT NULL AND token_expires_at <= now()
                FROM tenant_connection WHERE tenant = ? AND provider = ?""")
                .param(tenant).param(Connections.TRELLO)
                .query((rs, i) -> new Row(rs.getBytes(1), rs.getString(2), rs.getString(3), rs.getBoolean(4),
                        rs.getBoolean(5)))
                .optional()
                .orElseThrow(() -> new LendRefused("not_connected", false, "Trello is not connected for " + tenant
                        + ". Ask a Zer0 admin to connect it at " + reconnectUrl + "."));
        if (row.broken() != null) {
            throw broken(row.broken(), reconnectUrl);
        }
        if (row.expired()) {
            markBroken(tenant, "expired token");
            throw broken("expired token", reconnectUrl);
        }
        String key;
        String token;
        try {
            JsonObject o = JsonParser.parseString(secrets.decrypt(row.enc(), aad(tenant))).getAsJsonObject();
            key = o.get("key").getAsString();
            token = o.get("token").getAsString();
        } catch (RuntimeException e) {
            log.warn("trello_connection tenant={} action=lend decision=deny reason=unreadable", tenant);
            throw new LendRefused("unreadable", false, "Zer0 cannot read its Trello connection for " + tenant
                    + ". Ask a Zer0 admin to reconnect it at " + reconnectUrl + ".");
        }
        String username = row.username();
        if (row.stale()) {
            try {
                TrelloApi.Member member = trello.me(key, token);
                username = member.username();
                jdbc.sql("UPDATE tenant_connection SET verified_at = now(), account_login = ? "
                        + "WHERE tenant = ? AND provider = ?").param(username).param(tenant).param(Connections.TRELLO)
                        .update();
            } catch (TrelloApi.Refused e) {
                if (e.status == 401) {
                    markBroken(tenant, e.reason);
                    throw broken(e.reason, reconnectUrl);
                }
                throw new LendRefused("trello_error", true, "Trello did not confirm Zer0's connection right now "
                        + "(HTTP " + e.status + "). Try again in a minute.");
            } catch (TrelloApi.Unavailable e) {
                throw new LendRefused("trello_error", true, e.getMessage());
            }
        }
        return new Lent(key, token, username);
    }

    private static LendRefused broken(String reason, String reconnectUrl) {
        return new LendRefused("connection_broken", false, "Trello no longer accepts Zer0's connection (" + reason
                + "). Ask a Zer0 admin to reconnect it at " + reconnectUrl + ".");
    }

    private void markBroken(String tenant, String reason) {
        jdbc.sql("UPDATE tenant_connection SET broken_reason = ?, broken_at = now() WHERE tenant = ? AND provider = ?")
                .param(reason).param(tenant).param(Connections.TRELLO).update();
        log.warn("connection_change tenant={} provider=trello before=connected after=broken reason={} by=trello",
                tenant, reason.replace(' ', '_'));
    }

    /** The associated data binding a Trello secret to its tenant. */
    static String aad(String tenant) {
        return "tenant_connection:" + Connections.TRELLO + ":" + tenant;
    }
}
