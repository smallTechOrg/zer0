package com.zer0.identity;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * One-time authorization codes: random, valid 60 s, stored only as a SHA-256. Redeeming marks the code used in the
 * same statement that reads it, so a code is redeemed at most once even by two requests at the same moment.
 */
@Component
public class AuthCodes {

    static final Duration LIFETIME = Duration.ofSeconds(60);

    public record Code(String clientId, String userId, String tenant, String redirectUri, String codeChallenge,
            String nonce, boolean live) {}

    private final JdbcClient jdbc;

    public AuthCodes(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public String issue(String clientId, String userId, String tenant, String redirectUri, String codeChallenge,
            String nonce) {
        String code = Secrets.token(32);
        jdbc.sql("DELETE FROM oidc_code WHERE expires_at < now() - interval '1 hour'").update();
        jdbc.sql("""
                INSERT INTO oidc_code (code_hash, client_id, user_id, tenant, redirect_uri, code_challenge, nonce, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                .param(Secrets.sha256(code)).param(clientId).param(userId).param(tenant).param(redirectUri)
                .param(codeChallenge).param(nonce).param(OffsetDateTime.now().plus(LIFETIME)).update();
        return code;
    }

    /**
     * Redeems the code in one statement that also checks everything about it: unused, unexpired, issued to this
     * client for this redirect URI, and {@code challenge} (S256 of the presented verifier) equal to the stored one.
     * A request that fails any check does not use the code up. Empty when anything does not match.
     */
    public Optional<Code> redeem(String code, String clientId, String redirectUri, String challenge) {
        if (code == null || code.isEmpty() || code.length() > 200 || clientId == null || redirectUri == null
                || challenge == null) {
            return Optional.empty();
        }
        return jdbc.sql("""
                UPDATE oidc_code SET used_at = now()
                WHERE code_hash = ? AND used_at IS NULL AND expires_at > now() AND client_id = ? AND redirect_uri = ?
                  AND code_challenge = ?
                RETURNING client_id, user_id, tenant, redirect_uri, code_challenge, nonce, true AS live""")
                .param(Secrets.sha256(code)).param(clientId).param(redirectUri).param(challenge)
                .query((rs, i) -> new Code(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getBoolean(7))).optional();
    }
}
