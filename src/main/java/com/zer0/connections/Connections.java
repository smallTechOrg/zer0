package com.zer0.connections;

import java.time.OffsetDateTime;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * External connections a tenant has given Zer0 (V13 {@code tenant_connection}, SMA-202). GitHub: one installation of
 * Zer0's GitHub App per tenant; an installation belongs to at most one tenant. Trello (SMA-219, V19) is written by
 * {@link TrelloConnections}; finding and disconnecting work the same for both. Every change writes one audit line
 * {@code connection_change tenant provider before after by}.
 */
@Component
public class Connections {

    private static final Logger log = LoggerFactory.getLogger(Connections.class);

    public static final String GITHUB = "github";
    /** SMA-219: a Power-Up API key and token a tenant admin pasted ({@link TrelloConnections}). */
    public static final String TRELLO = "trello";

    /** One connection. {@code connectedByEmail} is null when unknown. */
    public record Connection(String tenant, String provider, String externalId, String accountLogin,
            String connectedByEmail, OffsetDateTime connectedAt) {}

    /** The outcome of connecting. */
    public enum Result { DONE, TAKEN }

    private final JdbcClient jdbc;

    public Connections(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Connection> find(String tenant, String provider) {
        return jdbc.sql("""
                SELECT c.tenant, c.provider, c.external_id, c.account_login, u.email, c.connected_at
                FROM tenant_connection c LEFT JOIN app_user u ON u.id = c.connected_by
                WHERE c.tenant = ? AND c.provider = ?""")
                .param(tenant).param(provider)
                .query((rs, i) -> new Connection(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getObject(6, OffsetDateTime.class)))
                .optional();
    }

    /** Connects (or replaces) the tenant's connection. TAKEN when another tenant already has this installation. */
    @Transactional
    public Result connect(String tenant, String provider, String externalId, String accountLogin, String by) {
        Optional<Connection> before = find(tenant, provider);
        boolean taken = jdbc.sql("SELECT 1 FROM tenant_connection WHERE provider = ? AND external_id = ? AND tenant <> ?")
                .param(provider).param(externalId).param(tenant).query(Integer.class).optional().isPresent();
        if (taken) {
            log.warn("connection_change tenant={} provider={} decision=deny reason=taken by={}", tenant, provider, by);
            return Result.TAKEN;
        }
        try {
            jdbc.sql("""
                    INSERT INTO tenant_connection (tenant, provider, external_id, account_login, connected_by)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (tenant, provider) DO UPDATE SET external_id = EXCLUDED.external_id,
                        account_login = EXCLUDED.account_login, connected_by = EXCLUDED.connected_by,
                        connected_at = now()""")
                    .param(tenant).param(provider).param(externalId).param(accountLogin).param(by).update();
        } catch (DuplicateKeyException e) {
            log.warn("connection_change tenant={} provider={} decision=deny reason=taken by={}", tenant, provider, by);
            return Result.TAKEN;
        }
        audit(tenant, provider, before.map(Connections::state).orElse("none"),
                provider + ":" + externalId + "@" + accountLogin, by);
        return Result.DONE;
    }

    /** Removes the tenant's connection; false when there was none. */
    @Transactional
    public boolean disconnect(String tenant, String provider, String by) {
        Optional<Connection> before = find(tenant, provider);
        if (before.isEmpty()) {
            return false;
        }
        jdbc.sql("DELETE FROM tenant_connection WHERE tenant = ? AND provider = ?").param(tenant).param(provider)
                .update();
        audit(tenant, provider, state(before.get()), "none", by);
        return true;
    }

    static String state(Connection c) {
        return c.provider() + ":" + c.externalId() + "@" + c.accountLogin();
    }

    static void audit(String tenant, String provider, String before, String after, String by) {
        log.info("connection_change tenant={} provider={} before={} after={} by={}", tenant, provider, before, after,
                by);
    }
}
