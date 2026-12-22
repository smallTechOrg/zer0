package com.zer0.identity;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Delegations (contract v1.1 C.1/C.2): opaque {@code z0d_} tokens an agent gets for a person by exchanging their ID
 * token or identity token, bound to that agent (client), the person and the tenant. Only a SHA-256 of each token is
 * stored; each subject token ({@code jti}) gives at most one delegation. Revoked by the agent (RFC 7009), on "sign out
 * everywhere" and when the person's membership is removed. Expired rows are deleted daily.
 */
@Component
public class Delegations {

    private static final Logger log = LoggerFactory.getLogger(Delegations.class);
    public static final String PREFIX = "z0d_";
    public static final String SOURCE_ID_TOKEN = "id_token";
    public static final String SOURCE_IDENTITY = "identity";

    /** A live delegation. */
    public record Grant(long id, String clientId, String userId, String tenant, String source, Instant createdAt,
            Instant expiresAt, String slackUserId) {}

    /** A newly issued delegation: the token (shown once) and when it expires. */
    public record Issued(String token, Instant expiresAt) {}

    /** Turns on {@link Scheduled} for the daily clean-up. */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class Schedule {}

    private final JdbcClient jdbc;

    public Delegations(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Issues a delegation for (client, person, tenant) from the subject token {@code subjectJti}. Empty when that
     * subject token was exchanged before (single use, enforced by the unique {@code subject_jti}).
     */
    public Optional<Issued> issue(String clientId, String userId, String tenant, String subjectJti, String source,
            Duration ttl, String slackUserId) {
        String token = PREFIX + Secrets.token(32);
        OffsetDateTime expires = OffsetDateTime.now(ZoneOffset.UTC).plus(ttl);
        int added = jdbc.sql("""
                INSERT INTO delegation_grant (token_hash, client_id, user_id, tenant, subject_jti, source, expires_at,
                    slack_user_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (subject_jti) DO NOTHING""")
                .param(Secrets.sha256(token)).param(clientId).param(userId).param(tenant).param(subjectJti)
                .param(source).param(expires).param(slackUserId).update();
        return added == 1 ? Optional.of(new Issued(token, expires.toInstant())) : Optional.empty();
    }

    /** The delegation when it exists, is unexpired, unrevoked and was issued to {@code clientId}; else empty. */
    public Optional<Grant> active(String token, String clientId) {
        if (token == null || !token.startsWith(PREFIX) || token.length() > 200 || clientId == null) {
            return Optional.empty();
        }
        return jdbc.sql("""
                SELECT id, client_id, user_id, tenant, source, created_at, expires_at, slack_user_id
                FROM delegation_grant
                WHERE token_hash = ? AND client_id = ? AND revoked_at IS NULL AND expires_at > now()""")
                .param(Secrets.sha256(token)).param(clientId)
                .query((rs, i) -> new Grant(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getObject(6, OffsetDateTime.class).toInstant(),
                        rs.getObject(7, OffsetDateTime.class).toInstant(), rs.getString(8)))
                .optional();
    }

    /** RFC 7009: revokes the delegation when it was issued to {@code clientId}. True when one was revoked now. */
    public boolean revoke(String token, String clientId) {
        if (token == null || !token.startsWith(PREFIX) || token.length() > 200 || clientId == null) {
            return false;
        }
        return jdbc.sql("""
                UPDATE delegation_grant SET revoked_at = now()
                WHERE token_hash = ? AND client_id = ? AND revoked_at IS NULL""")
                .param(Secrets.sha256(token)).param(clientId).update() == 1;
    }

    /** "Sign out everywhere": revokes every delegation of the person. Returns how many were revoked. */
    public int revokeAll(String userId) {
        int n = jdbc.sql("UPDATE delegation_grant SET revoked_at = now() WHERE user_id = ? AND revoked_at IS NULL")
                .param(userId).update();
        if (n > 0) {
            log.info("Delegations: revoked {} of user {}", n, userId);
        }
        return n;
    }

    /** Membership removed: revokes the person's delegations in that tenant. Returns how many were revoked. */
    public int revokeAll(String userId, String tenant) {
        int n = jdbc.sql("""
                UPDATE delegation_grant SET revoked_at = now()
                WHERE user_id = ? AND tenant = ? AND revoked_at IS NULL""").param(userId).param(tenant).update();
        if (n > 0) {
            log.info("Delegations: revoked {} of user {} in {}", n, userId, tenant);
        }
        return n;
    }

    /** Deletes expired delegations (daily). Their subject tokens expired long before, so single use still holds. */
    @Scheduled(initialDelayString = "PT1H", fixedDelayString = "P1D")
    public int purgeExpired() {
        int n = jdbc.sql("DELETE FROM delegation_grant WHERE expires_at < now()").update();
        if (n > 0) {
            log.info("Delegations: deleted {} expired", n);
        }
        return n;
    }
}
