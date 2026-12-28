package com.zer0.connections;

import com.zer0.identity.GoogleSignIn;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * People's Google connections held by Zer0 (SMA-190, V15 {@code google_connection}): one per person per tenant, made
 * on /me with Google's consent. The refresh token is stored encrypted with AES-256-GCM under
 * ZER0_GOOGLE_CONNECTIONS_KEY (base64, 32 bytes; the tenant and person are the associated data, so a row cannot be
 * moved to someone else; {@link ConnectionSecrets}). Without the key, Google connections are off. Every change
 * writes one audit line {@code google_connection tenant user action}; never a token.
 */
@Component
public class GoogleConnections {

    private static final Logger log = LoggerFactory.getLogger(GoogleConnections.class);

    /** A connection as pages and the token exchange see it (no token). */
    public record Connection(String tenant, String userId, String googleEmail, Set<String> scopes,
            OffsetDateTime connectedAt, OffsetDateTime lastUsedAt) {

        /** The Zer0 scopes (google:*) the granted Google scopes cover. */
        public List<String> zer0Scopes() {
            return GoogleLending.SCOPES.stream().filter(s -> scopes.contains(GoogleLending.GOOGLE_SCOPES.get(s)))
                    .toList();
        }
    }

    private final JdbcClient jdbc;
    private final GoogleSignIn google;
    private final ConnectionSecrets secrets;

    public GoogleConnections(JdbcClient jdbc, GoogleSignIn google, ConnectionSecrets secrets) {
        this.jdbc = jdbc;
        this.google = google;
        this.secrets = secrets;
    }

    /** Whether people can connect Google: Google sign-in is set up and there is an encryption key. */
    public boolean configured() {
        return secrets.configured() && google.configured();
    }

    public Optional<Connection> find(String tenant, String userId) {
        return jdbc.sql("""
                SELECT tenant, user_id, google_email, scopes, connected_at, last_used_at FROM google_connection
                WHERE tenant = ? AND user_id = ?""").param(tenant).param(userId)
                .query((rs, i) -> new Connection(rs.getString(1), rs.getString(2), rs.getString(3),
                        Set.of((String[]) rs.getArray(4).getArray()), rs.getObject(5, OffsetDateTime.class),
                        rs.getObject(6, OffsetDateTime.class)))
                .optional();
    }

    /** Stores (or replaces) the person's connection in the tenant. */
    public void save(String tenant, String userId, GoogleSignIn.Connected c) {
        requireKey();
        jdbc.sql("""
                INSERT INTO google_connection (tenant, user_id, google_sub, google_email, scopes, refresh_enc)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant, user_id) DO UPDATE SET google_sub = EXCLUDED.google_sub,
                    google_email = EXCLUDED.google_email, scopes = EXCLUDED.scopes,
                    refresh_enc = EXCLUDED.refresh_enc, connected_at = now(), last_used_at = NULL""")
                .param(tenant).param(userId).param(c.identity().sub()).param(c.identity().email())
                .param(c.scopes().toArray(String[]::new)).param(encrypt(c.refreshToken(), tenant, userId)).update();
        log.info("google_connection tenant={} user={} action=connect scopes={}", tenant, userId, c.scopes().size());
    }

    /** Removes the connection and asks Google to revoke it. False when there was none. */
    public boolean disconnect(String tenant, String userId, String why) {
        Optional<byte[]> enc = jdbc.sql("DELETE FROM google_connection WHERE tenant = ? AND user_id = ? "
                + "RETURNING refresh_enc").param(tenant).param(userId).query(byte[].class).optional();
        if (enc.isEmpty()) {
            return false;
        }
        log.info("google_connection tenant={} user={} action=disconnect reason={}", tenant, userId, why);
        if (secrets.configured()) {
            try {
                google.revoke(decrypt(enc.get(), tenant, userId));
            } catch (IllegalStateException e) {
                // a row we cannot read: nothing to revoke
            }
        }
        return true;
    }

    /** Why lending failed, in words for the person, with Google's error code when it has one. */
    public static final class LendRefused extends RuntimeException {
        public final String reason;

        LendRefused(String reason, String message) {
            super(message, null, false, false);
            this.reason = reason;
        }
    }

    /**
     * A Google access token for the person in the tenant, narrowed to these Google scopes. Refuses when there is no
     * connection or it lacks a scope. When Google says the grant is gone (revoked, expired, password change), the
     * connection is removed so /me asks to connect again.
     */
    public GoogleSignIn.AccessToken lend(String tenant, String userId, Set<String> googleScopes, String meUrl) {
        requireKey();
        byte[] enc = jdbc.sql("SELECT refresh_enc FROM google_connection WHERE tenant = ? AND user_id = ?")
                .param(tenant).param(userId).query(byte[].class).optional()
                .orElseThrow(() -> new LendRefused("not_connected", "Google is not connected for you in " + tenant
                        + ". Connect it at " + meUrl + "."));
        Connection c = find(tenant, userId).orElseThrow();
        for (String s : googleScopes) {
            if (!c.scopes().contains(s)) {
                throw new LendRefused("scope_not_granted", "Your Google connection does not allow this yet. "
                        + "Connect Google again at " + meUrl + " to allow it.");
            }
        }
        try {
            GoogleSignIn.AccessToken token = google.refresh(decrypt(enc, tenant, userId), googleScopes);
            jdbc.sql("UPDATE google_connection SET last_used_at = now() WHERE tenant = ? AND user_id = ? AND "
                    + "(last_used_at IS NULL OR last_used_at < now() - interval '5 minutes')")
                    .param(tenant).param(userId).update();
            return token;
        } catch (GoogleSignIn.GoogleException e) {
            if ("invalid_grant".equals(e.error)) {
                disconnect(tenant, userId, "google_invalid_grant");
                throw new LendRefused("connection_gone", "Google no longer accepts your connection (it was removed "
                        + "or expired). Connect Google again at " + meUrl + ".");
            }
            throw new LendRefused("google_error", e.getMessage());
        }
    }

    private void requireKey() {
        if (!secrets.configured()) {
            throw new LendRefused("not_configured", "Google connections are not set up in Zer0 yet.");
        }
    }

    byte[] encrypt(String plain, String tenant, String userId) {
        return secrets.encrypt(plain, aad(tenant, userId));
    }

    String decrypt(byte[] blob, String tenant, String userId) {
        try {
            return secrets.decrypt(blob, aad(tenant, userId));
        } catch (IllegalStateException e) {
            throw new IllegalStateException("could not decrypt the Google connection", e);
        }
    }

    /** The associated data of a person's row (unchanged since V15: existing rows keep decrypting). */
    static String aad(String tenant, String userId) {
        return "google_connection:" + tenant + ":" + userId;
    }
}
