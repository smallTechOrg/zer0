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

    /** Marks the code used and returns it; empty when unknown or already used. {@code live} is false once expired. */
    public Optional<Code> redeem(String code) {
        if (code == null || code.isEmpty() || code.length() > 200) {
            return Optional.empty();
        }
        return jdbc.sql("""
                UPDATE oidc_code SET used_at = now() WHERE code_hash = ? AND used_at IS NULL
                RETURNING client_id, user_id, tenant, redirect_uri, code_challenge, nonce, expires_at > now() AS live""")
                .param(Secrets.sha256(code))
                .query((rs, i) -> new Code(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getBoolean(7))).optional();
    }
}
