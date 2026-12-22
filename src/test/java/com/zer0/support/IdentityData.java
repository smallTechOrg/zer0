package com.zer0.support;

import com.zer0.identity.Secrets;
import jakarta.servlet.http.Cookie;
import java.time.OffsetDateTime;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Test data for the identity tables: a clean slate, people, memberships, roles and signed-in browsers. */
public final class IdentityData {

    /** A browser signed in to Zer0: its session cookie and the session's CSRF token. */
    public record Browser(Cookie cookie, String csrf) {}

    private IdentityData() {}

    /**
     * Back to the state after the migrations: tenant smalltech (smalltech.in, tools0 viewer by default) without
     * members or Slack workspace, no people, no sessions, and only the OIDC clients from the environment.
     */
    public static void reset(JdbcClient jdbc) {
        jdbc.sql("TRUNCATE app_user, invite, slack_workspace, slack_user_link, oidc_code, web_session, login_state, "
                + "membership, agent_role, slack_link_code, tenant_removed_email, preassigned_role, agent_link, delegation_grant, tenant_connection, mcp_grant, mcp_client, google_connection, figma_connection, linkedin_connection "
                + "CASCADE").update();
        jdbc.sql("DELETE FROM oidc_client WHERE managed_by = 'admin'").update();
        jdbc.sql("DELETE FROM tenant WHERE slug <> 'smalltech'").update();
        jdbc.sql("UPDATE tenant SET name = 'smallTech', google_domain = 'smalltech.in', had_owner = false, claude_enabled = false WHERE slug = 'smalltech'").update();
        jdbc.sql("DELETE FROM tenant_default_role").update();
        jdbc.sql("INSERT INTO tenant_default_role (tenant, agent, role) VALUES ('smalltech', 'tools0', 'viewer')").update();
    }

    /** A person who has signed in with Google before. Returns their id. */
    public static String user(JdbcClient jdbc, String email) {
        String id = Secrets.userId();
        jdbc.sql("INSERT INTO app_user (id, google_sub, email, name, last_login_at) VALUES (?, ?, ?, ?, now())")
                .param(id).param("g-" + id).param(email).param(email.substring(0, email.indexOf('@'))).update();
        return id;
    }

    public static void tenant(JdbcClient jdbc, String slug, String name) {
        jdbc.sql("INSERT INTO tenant (slug, name) VALUES (?, ?) ON CONFLICT DO NOTHING").param(slug).param(name).update();
    }

    public static void member(JdbcClient jdbc, String tenant, String userId, String tenantRole) {
        jdbc.sql("INSERT INTO membership (tenant, user_id, tenant_role) VALUES (?, ?, ?)").param(tenant).param(userId)
                .param(tenantRole).update();
    }

    public static void role(JdbcClient jdbc, String tenant, String userId, String agent, String role) {
        jdbc.sql("INSERT INTO agent_role (tenant, user_id, agent, role) VALUES (?, ?, ?, ?)").param(tenant).param(userId)
                .param(agent).param(role).update();
    }

    /** Signs the person in (a Zer0 session as /auth/google/callback would create). */
    public static Browser signIn(JdbcClient jdbc, String userId) {
        String value = Secrets.token(32);
        String csrf = Secrets.token(24);
        jdbc.sql("INSERT INTO web_session (id_hash, user_id, csrf, expires_at) VALUES (?, ?, ?, ?)")
                .param(Secrets.sha256(value)).param(userId).param(csrf).param(OffsetDateTime.now().plusDays(1)).update();
        return new Browser(new Cookie("__Host-zer0_session", value), csrf);
    }
}
