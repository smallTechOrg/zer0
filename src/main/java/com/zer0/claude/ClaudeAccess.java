package com.zer0.claude;

import com.nimbusds.jwt.JWTClaimsSet;
import com.zer0.identity.IdentityTokens;
import com.zer0.identity.Secrets;
import com.zer0.identity.SigningKeys;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * SMA-225: Claude (or another MCP client) using Zer0's {@code /mcp} as a person. Clients register themselves (RFC
 * 7591) as public clients, with only Claude's return addresses or a loopback one (Claude Code). A sign-in makes a
 * grant for one person in one tenant; the grant hands out 1-hour access tokens (JWTs for the {@code /mcp} resource
 * that name the grant) and a 30-day refresh token that rotates on every use. Revoking the grant stops both at once.
 */
@Component
public class ClaudeAccess {

    public static final String TYP = "zer0-mcp";
    public static final Duration ACCESS_LIFETIME = Duration.ofHours(1);
    static final Duration REFRESH_LIFETIME = Duration.ofDays(30);
    /** Registrations that never led to a sign-in are dropped after this long. */
    static final Duration UNUSED_CLIENT = Duration.ofDays(1);
    /** At most this many registrations per hour, across everyone. */
    static final int REGISTRATIONS_PER_HOUR = 300;

    /** Claude's own sites: any https return address there is allowed. */
    static final java.util.Set<String> CLAUDE_HOSTS = java.util.Set.of("claude.ai", "claude.com", "www.claude.ai",
            "www.claude.com");

        public record Client(String clientId, String name, List<String> redirectUris) {}

    /** A grant as an access token or the /me page sees it. */
    public record Grant(String id, String clientId, String clientName, String userId, String tenant,
            OffsetDateTime createdAt, OffsetDateTime lastUsedAt) {}

    /** What the token endpoint hands out. */
    public record Tokens(String accessToken, String refreshToken, long expiresIn) {}

    public enum Registration { OK, BAD_REDIRECT, TOO_MANY }

    public record Registered(Registration outcome, Client client) {}

    private final JdbcClient jdbc;
    private final SigningKeys keys;
    private final IdentityTokens tokens;
    private final List<String> allowedRedirects;

    public ClaudeAccess(JdbcClient jdbc, SigningKeys keys, IdentityTokens tokens,
            @Value("${zer0.claude.redirect-uris:https://claude.ai/api/mcp/auth_callback,"
                    + "https://claude.com/api/mcp/auth_callback}") String redirects) {
        this.jdbc = jdbc;
        this.keys = keys;
        this.tokens = tokens;
        this.allowedRedirects = Arrays.stream(redirects.split(",")).map(String::strip).filter(s -> !s.isEmpty())
                .toList();
    }

    /** The resource the access tokens are for: {@code <issuer>/mcp}. */
    public String resource() {
        return tokens.issuer() + "/mcp";
    }

    /** Claude's return addresses (exact), or a loopback http address on any port (Claude Code, RFC 8252). */
    public boolean redirectAllowed(String uri) {
        if (uri == null || uri.length() > 500 || uri.contains("#")) {
            return false;
        }
        if (allowedRedirects.contains(uri)) {
            return true;
        }
        try {
            URI u = new URI(uri);
            if ("https".equals(u.getScheme()) && u.getUserInfo() == null && u.getPort() < 0
                    && CLAUDE_HOSTS.contains(u.getHost())) {
                return true; // any return path on Claude's own sites
            }
            return "http".equals(u.getScheme()) && u.getUserInfo() == null
                    && ("localhost".equals(u.getHost()) || "127.0.0.1".equals(u.getHost()) || "[::1]".equals(u.getHost()));
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    // ---- clients ----

    public Registered register(String name, List<String> redirectUris) {
        if (redirectUris == null || redirectUris.isEmpty() || redirectUris.size() > 10
                || !redirectUris.stream().allMatch(this::redirectAllowed)) {
            return new Registered(Registration.BAD_REDIRECT, null);
        }
        jdbc.sql("""
                DELETE FROM mcp_client c WHERE c.created_at < ? AND c.last_used_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM mcp_grant g WHERE g.client_id = c.client_id)""")
                .param(OffsetDateTime.now().minus(UNUSED_CLIENT)).update();
        long recent = jdbc.sql("SELECT count(*) FROM mcp_client WHERE created_at > now() - interval '1 hour'")
                .query(Long.class).single();
        if (recent >= REGISTRATIONS_PER_HOUR) {
            return new Registered(Registration.TOO_MANY, null);
        }
        String clean = name == null || name.isBlank() ? "MCP client" : name.strip();
        if (clean.length() > 80) {
            clean = clean.substring(0, 80);
        }
        String id = "mcp_" + Secrets.token(18);
        jdbc.sql("INSERT INTO mcp_client (client_id, client_name, redirect_uris) VALUES (?, ?, ?)")
                .param(id).param(clean).param(redirectUris.toArray(String[]::new)).update();
        return new Registered(Registration.OK, new Client(id, clean, List.copyOf(redirectUris)));
    }

    public Optional<Client> client(String clientId) {
        if (clientId == null || !clientId.startsWith("mcp_") || clientId.length() > 64) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT client_id, client_name, redirect_uris FROM mcp_client WHERE client_id = ?")
                .param(clientId).query((rs, i) -> new Client(rs.getString(1), rs.getString(2),
                        List.of((String[]) rs.getArray(3).getArray()))).optional();
    }

    // ---- tenants ----

    public boolean enabled(String tenant) {
        return jdbc.sql("SELECT claude_enabled FROM tenant WHERE slug = ?").param(tenant).query(Boolean.class)
                .optional().orElse(false);
    }

    public void setEnabled(String tenant, boolean enabled) {
        jdbc.sql("UPDATE tenant SET claude_enabled = ? WHERE slug = ?").param(enabled).param(tenant).update();
    }

    // ---- grants ----

    /** A new grant after a sign-in, with its first tokens. */
    public Tokens grant(String clientId, String userId, String tenant) {
        String id = "g_" + Secrets.token(18);
        String refresh = Secrets.token(32);
        jdbc.sql("""
                INSERT INTO mcp_grant (id, client_id, user_id, tenant, refresh_hash, refresh_expires_at, last_used_at)
                VALUES (?, ?, ?, ?, ?, ?, now())""")
                .param(id).param(clientId).param(userId).param(tenant).param(Secrets.sha256(refresh))
                .param(OffsetDateTime.now().plus(REFRESH_LIFETIME)).update();
        jdbc.sql("UPDATE mcp_client SET last_used_at = now() WHERE client_id = ?").param(clientId).update();
        return new Tokens(access(id, clientId, userId, tenant), refresh, ACCESS_LIFETIME.toSeconds());
    }

    /**
     * Uses a refresh token once: the grant gets a new one (the old stops working) and a new access token. Empty when
     * the token is unknown, already used, expired, revoked, or not this client's.
     */
    public Optional<Grant> rotate(String refreshToken, String clientId, String[] newRefresh) {
        if (refreshToken == null || refreshToken.length() > 200 || clientId == null) {
            return Optional.empty();
        }
        String next = Secrets.token(32);
        Optional<Grant> g = jdbc.sql("""
                UPDATE mcp_grant SET refresh_hash = ?, refresh_expires_at = ?, last_used_at = now()
                WHERE refresh_hash = ? AND client_id = ? AND revoked_at IS NULL AND refresh_expires_at > now()
                RETURNING id, client_id, user_id, tenant, created_at, last_used_at""")
                .param(Secrets.sha256(next)).param(OffsetDateTime.now().plus(REFRESH_LIFETIME))
                .param(Secrets.sha256(refreshToken)).param(clientId)
                .query((rs, i) -> new Grant(rs.getString(1), rs.getString(2), null, rs.getString(3), rs.getString(4),
                        rs.getObject(5, OffsetDateTime.class), rs.getObject(6, OffsetDateTime.class))).optional();
        g.ifPresent(x -> newRefresh[0] = next);
        return g;
    }

    public String access(String grantId, String clientId, String userId, String tenant) {
        Instant now = tokens.clock().instant();
        return keys.sign(new JWTClaimsSet.Builder().issuer(tokens.issuer()).audience(resource()).subject(userId)
                .claim("tenant", tenant).claim("typ", TYP).claim("gid", grantId).claim("client_id", clientId)
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plus(ACCESS_LIFETIME)))
                .jwtID(Secrets.token(16)).build());
    }

    /** The live grant an access token stands for, or empty (bad signature, wrong kind or resource, expired, revoked). */
    public Optional<Grant> verify(String accessToken) {
        Optional<JWTClaimsSet> claims = tokens.verifyOwn(accessToken);
        if (claims.isEmpty()) {
            return Optional.empty();
        }
        JWTClaimsSet c = claims.get();
        try {
            if (!TYP.equals(c.getStringClaim("typ")) || c.getAudience() == null || !c.getAudience().contains(resource())
                    || c.getExpirationTime() == null
                    || !c.getExpirationTime().toInstant().isAfter(tokens.clock().instant())) {
                return Optional.empty();
            }
            String gid = c.getStringClaim("gid");
            return gid == null ? Optional.empty() : liveGrant(gid).filter(g -> g.userId().equals(c.getSubject()));
        } catch (java.text.ParseException e) {
            return Optional.empty();
        }
    }

    private Optional<Grant> liveGrant(String id) {
        return jdbc.sql("""
                SELECT g.id, g.client_id, c.client_name, g.user_id, g.tenant, g.created_at, g.last_used_at
                FROM mcp_grant g JOIN mcp_client c ON c.client_id = g.client_id
                WHERE g.id = ? AND g.revoked_at IS NULL""").param(id).query(ClaudeAccess::row).optional();
    }

    /** The person's live grants, newest first. */
    public List<Grant> grants(String userId) {
        return jdbc.sql("""
                SELECT g.id, g.client_id, c.client_name, g.user_id, g.tenant, g.created_at, g.last_used_at
                FROM mcp_grant g JOIN mcp_client c ON c.client_id = g.client_id
                WHERE g.user_id = ? AND g.revoked_at IS NULL AND g.refresh_expires_at > now()
                ORDER BY g.created_at DESC""").param(userId).query(ClaudeAccess::row).list();
    }

    /** Revokes one of the person's grants. True when something was revoked. */
    public boolean revoke(String grantId, String userId) {
        return jdbc.sql("UPDATE mcp_grant SET revoked_at = now() WHERE id = ? AND user_id = ? AND revoked_at IS NULL")
                .param(grantId).param(userId).update() > 0;
    }

    /** Revokes the grant a refresh token belongs to (RFC 7009 for public clients). */
    public boolean revokeByRefresh(String refreshToken, String clientId) {
        if (refreshToken == null || refreshToken.length() > 200) {
            return false;
        }
        return jdbc.sql("UPDATE mcp_grant SET revoked_at = now() WHERE refresh_hash = ? AND client_id = ? "
                + "AND revoked_at IS NULL").param(Secrets.sha256(refreshToken)).param(clientId).update() > 0;
    }

    public void touch(String grantId) {
        jdbc.sql("UPDATE mcp_grant SET last_used_at = now() WHERE id = ? AND (last_used_at IS NULL "
                + "OR last_used_at < now() - interval '5 minutes')").param(grantId).update();
    }

    private static Grant row(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Grant(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getObject(6, OffsetDateTime.class), rs.getObject(7, OffsetDateTime.class));
    }
}
