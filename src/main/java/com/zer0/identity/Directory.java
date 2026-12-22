package com.zer0.identity;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Tenants, people, memberships, agent roles, invites and Slack links in Postgres (V3__identity.sql). */
@Repository
public class Directory {

    public record Tenant(String slug, String name, String googleDomain) {}

    public record AppUser(String id, String googleSub, String email, String name, String picture,
            OffsetDateTime lastLoginAt) {

        /** True once the person has signed in with Google (rows made from an invite or Slack have no sub). */
        public boolean signedIn() {
            return googleSub != null;
        }
    }

    public record Membership(String tenant, String tenantName, String tenantRole) {}

    /** A member of a tenant with their agent roles (agent to role). */
    public record Member(AppUser user, String tenantRole, Map<String, String> roles) {}

    public record Invite(String email, String tenantRole, String invitedBy, OffsetDateTime createdAt) {}

    public record SlackLink(String teamId, String slackUserId, String tenant) {}

    private final JdbcClient jdbc;
    private final Delegations delegations;

    public Directory(JdbcClient jdbc, Delegations delegations) {
        this.jdbc = jdbc;
        this.delegations = delegations;
    }

    // ---- tenants ----

    public Optional<Tenant> tenant(String slug) {
        return jdbc.sql("SELECT slug, name, google_domain FROM tenant WHERE slug = ?").param(slug)
                .query((rs, i) -> new Tenant(rs.getString(1), rs.getString(2), rs.getString(3))).optional();
    }

    /** Creates the tenant when it does not exist yet (name = slug, no auto-join domain). */
    public void ensureTenant(String slug) {
        jdbc.sql("INSERT INTO tenant (slug, name) VALUES (?, ?) ON CONFLICT DO NOTHING").param(slug).param(slug).update();
    }

    /** Tenants whose auto-join domain is this one. */
    public List<Tenant> tenantsByDomain(String domain) {
        if (domain == null || domain.isBlank()) {
            return List.of();
        }
        return jdbc.sql("SELECT slug, name, google_domain FROM tenant WHERE google_domain = ? ORDER BY slug")
                .param(Roles.lower(domain))
                .query((rs, i) -> new Tenant(rs.getString(1), rs.getString(2), rs.getString(3))).list();
    }

    public void setDomain(String tenant, String domain) {
        jdbc.sql("UPDATE tenant SET google_domain = ? WHERE slug = ?")
                .param(domain == null || domain.isBlank() ? null : Roles.lower(domain)).param(tenant).update();
    }

    public Map<String, String> defaultRoles(String tenant) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.sql("SELECT agent, role FROM tenant_default_role WHERE tenant = ? ORDER BY agent").param(tenant)
                .query(rs -> {
                    out.put(rs.getString(1), rs.getString(2));
                });
        return out;
    }

    @Transactional
    public void setDefaultRoles(String tenant, Map<String, String> roles) {
        jdbc.sql("DELETE FROM tenant_default_role WHERE tenant = ?").param(tenant).update();
        roles.forEach((agent, role) -> {
            if (Roles.validAgentName(agent) && Roles.validAgentRole(role)) {
                jdbc.sql("INSERT INTO tenant_default_role (tenant, agent, role) VALUES (?, ?, ?)")
                        .param(tenant).param(agent).param(role).update();
            }
        });
    }

    /**
     * True once the tenant has ever had an owner (set for good by a trigger). Until then Zer0 keeps the legacy
     * per-agent Slack lists for it and ZER0_BOOTSTRAP_OWNERS may claim it.
     */
    public boolean hadOwner(String tenant) {
        return jdbc.sql("SELECT had_owner FROM tenant WHERE slug = ?").param(tenant).query(Boolean.class).optional()
                .orElse(false);
    }

    /** True when the tenant has an owner now. */
    public boolean hasOwner(String tenant) {
        return jdbc.sql("SELECT count(*) FROM membership WHERE tenant = ? AND tenant_role = 'owner'").param(tenant)
                .query(Long.class).single() > 0;
    }

    public long ownerCount(String tenant) {
        return jdbc.sql("SELECT count(*) FROM membership WHERE tenant = ? AND tenant_role = 'owner'").param(tenant)
                .query(Long.class).single();
    }

    // ---- people ----

    private static final String USER_COLUMNS = "id, google_sub, email, name, picture, last_login_at";

    private static AppUser user(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new AppUser(rs.getString("id"), rs.getString("google_sub"), rs.getString("email"), rs.getString("name"),
                rs.getString("picture"), rs.getObject("last_login_at", OffsetDateTime.class));
    }

    public Optional<AppUser> user(String id) {
        return jdbc.sql("SELECT " + USER_COLUMNS + " FROM app_user WHERE id = ?").param(id)
                .query((rs, i) -> user(rs)).optional();
    }

    public Optional<AppUser> userBySub(String sub) {
        return jdbc.sql("SELECT " + USER_COLUMNS + " FROM app_user WHERE google_sub = ?").param(sub)
                .query((rs, i) -> user(rs)).optional();
    }

    public Optional<AppUser> userByEmail(String email) {
        return jdbc.sql("SELECT " + USER_COLUMNS + " FROM app_user WHERE lower(email) = ?").param(Roles.lower(email))
                .query((rs, i) -> user(rs)).optional();
    }

    /** A new person; {@code googleSub} null for one made from an invite match or a Slack profile. */
    public AppUser createUser(String googleSub, String email, String name, String picture) {
        String id = Secrets.userId();
        jdbc.sql("INSERT INTO app_user (id, google_sub, email, name, picture, last_login_at) VALUES (?, ?, ?, ?, ?, ?)")
                .param(id).param(googleSub).param(email.strip()).param(name).param(picture)
                .param(googleSub == null ? null : OffsetDateTime.now()).update();
        return user(id).orElseThrow();
    }

    /** Records a Google sign-in: the sub (first time), current email, name and picture, and the time. */
    public void recordLogin(String id, String googleSub, String email, String name, String picture) {
        jdbc.sql("UPDATE app_user SET google_sub = ?, email = ?, name = coalesce(?, name), picture = ?, "
                + "last_login_at = now() WHERE id = ?")
                .param(googleSub).param(email.strip()).param(name).param(picture).param(id).update();
    }

    // ---- memberships and roles ----

    public List<Membership> memberships(String userId) {
        return jdbc.sql("""
                SELECT m.tenant, t.name, m.tenant_role FROM membership m JOIN tenant t ON t.slug = m.tenant
                WHERE m.user_id = ? ORDER BY m.tenant""").param(userId)
                .query((rs, i) -> new Membership(rs.getString(1), rs.getString(2), rs.getString(3))).list();
    }

    public Optional<String> tenantRole(String tenant, String userId) {
        return jdbc.sql("SELECT tenant_role FROM membership WHERE tenant = ? AND user_id = ?").param(tenant)
                .param(userId).query(String.class).optional();
    }

    /**
     * Makes the person a member when they are not one yet, with the tenant's default agent roles. Returns true when
     * a membership was created. An existing membership is left as it is.
     */
    @Transactional
    public boolean join(String tenant, String userId, String tenantRole) {
        int added = jdbc.sql("INSERT INTO membership (tenant, user_id, tenant_role) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                .param(tenant).param(userId).param(tenantRole).update();
        if (added == 0) {
            return false;
        }
        jdbc.sql("DELETE FROM tenant_removed_email WHERE tenant = ? AND email = (SELECT lower(email) FROM app_user WHERE id = ?)")
                .param(tenant).param(userId).update();
        jdbc.sql("""
                INSERT INTO agent_role (tenant, user_id, agent, role)
                SELECT tenant, ?, agent, role FROM tenant_default_role WHERE tenant = ?
                ON CONFLICT DO NOTHING""").param(userId).param(tenant).update();
        // Roles an admin set for this email before the person joined win over the defaults, and are used up.
        jdbc.sql("""
                INSERT INTO agent_role (tenant, user_id, agent, role)
                SELECT p.tenant, ?, p.agent, p.role FROM preassigned_role p
                WHERE p.tenant = ? AND p.email = (SELECT lower(email) FROM app_user WHERE id = ?)
                ON CONFLICT (tenant, user_id, agent) DO UPDATE SET role = EXCLUDED.role""")
                .param(userId).param(tenant).param(userId).update();
        jdbc.sql("DELETE FROM preassigned_role WHERE tenant = ? AND email = (SELECT lower(email) FROM app_user WHERE id = ?)")
                .param(tenant).param(userId).update();
        return true;
    }

    /** Agent roles waiting for an email that is not a member yet (see {@link #preassign}). */
    public record Preassigned(String email, Map<String, String> roles, String assignedBy) {}

    /**
     * Sets the agent roles this email gets when it joins the tenant (replacing any earlier ones; an empty map clears
     * them). They apply in {@link #join}, over the default roles. They give no membership by themselves.
     */
    @Transactional
    public void preassign(String tenant, String email, Map<String, String> roles, String assignedBy) {
        jdbc.sql("DELETE FROM preassigned_role WHERE tenant = ? AND email = ?").param(tenant).param(Roles.lower(email))
                .update();
        roles.forEach((agent, role) -> jdbc.sql("""
                INSERT INTO preassigned_role (tenant, email, agent, role, assigned_by) VALUES (?, ?, ?, ?, ?)""")
                .param(tenant).param(Roles.lower(email)).param(agent).param(role).param(assignedBy).update());
    }

    public List<Preassigned> preassigned(String tenant) {
        Map<String, Map<String, String>> roles = new java.util.TreeMap<>();
        Map<String, String> by = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT p.email, p.agent, p.role, u.email FROM preassigned_role p
                LEFT JOIN app_user u ON u.id = p.assigned_by WHERE p.tenant = ? ORDER BY p.email, p.agent""")
                .param(tenant).query(rs -> {
                    roles.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>()).put(rs.getString(2), rs.getString(3));
                    by.put(rs.getString(1), rs.getString(4));
                });
        List<Preassigned> out = new ArrayList<>();
        roles.forEach((email, r) -> out.add(new Preassigned(email, r, by.get(email))));
        return out;
    }

    /** The outcome of an admin's change to a membership. */
    public enum Change { DONE, NOT_MEMBER, NOT_ALLOWED, OWNERS_ONLY, LAST_OWNER }

    /**
     * Changes a member's tenant role ({@code newRole}) or removes them ({@code newRole} null), on behalf of
     * {@code actorId}. Runs with the tenant row locked, so concurrent changes are serialised and every check (the
     * actor still manages the tenant, only owners touch owners, at least one owner remains) sees the latest state.
     */
    @Transactional
    public Change changeMembership(String tenant, String actorId, String targetId, String newRole) {
        jdbc.sql("SELECT slug FROM tenant WHERE slug = ? FOR UPDATE").param(tenant).query(String.class).optional();
        String actor = tenantRole(tenant, actorId).orElse(null);
        if (!Roles.manages(actor)) {
            return Change.NOT_ALLOWED;
        }
        Optional<String> current = tenantRole(tenant, targetId);
        if (current.isEmpty()) {
            return Change.NOT_MEMBER;
        }
        boolean touchesOwner = "owner".equals(current.get()) || "owner".equals(newRole);
        if (touchesOwner && !"owner".equals(actor)) {
            return Change.OWNERS_ONLY;
        }
        if ("owner".equals(current.get()) && !"owner".equals(newRole) && ownerCount(tenant) <= 1) {
            return Change.LAST_OWNER;
        }
        if (newRole == null) {
            removeMember(tenant, targetId);
        } else {
            setTenantRole(tenant, targetId, newRole);
        }
        return Change.DONE;
    }

    public void setTenantRole(String tenant, String userId, String tenantRole) {
        jdbc.sql("UPDATE membership SET tenant_role = ? WHERE tenant = ? AND user_id = ?").param(tenantRole)
                .param(tenant).param(userId).update();
    }

    /**
     * Removes the member, revokes their delegations in this tenant (contract v1.1 C.2) and remembers their email as
     * removed from this tenant (see {@link #removedEmail}).
     */
    @Transactional
    public void removeMember(String tenant, String userId) {
        jdbc.sql("DELETE FROM membership WHERE tenant = ? AND user_id = ?").param(tenant).param(userId).update();
        delegations.revokeAll(userId, tenant);
        jdbc.sql("""
                INSERT INTO tenant_removed_email (tenant, email) SELECT ?, lower(email) FROM app_user WHERE id = ?
                ON CONFLICT (tenant, email) DO UPDATE SET removed_at = now()""").param(tenant).param(userId).update();
    }

    /** True when an admin removed this email from the tenant (and it has not joined again since). */
    public boolean removedEmail(String tenant, String email) {
        return email != null && jdbc.sql("SELECT count(*) FROM tenant_removed_email WHERE tenant = ? AND email = ?")
                .param(tenant).param(Roles.lower(email)).query(Long.class).single() > 0;
    }

    /** This person's roles per agent in the tenant (none when not a member). */
    public Map<String, String> agentRoles(String tenant, String userId) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.sql("SELECT agent, role FROM agent_role WHERE tenant = ? AND user_id = ? ORDER BY agent").param(tenant)
                .param(userId).query(rs -> {
                    out.put(rs.getString(1), rs.getString(2));
                });
        return out;
    }

    /** Sets (or, with a null role, removes) a person's role for an agent. The person must be a member. */
    public void setAgentRole(String tenant, String userId, String agent, String role) {
        if (role == null) {
            jdbc.sql("DELETE FROM agent_role WHERE tenant = ? AND user_id = ? AND agent = ?").param(tenant)
                    .param(userId).param(agent).update();
        } else {
            jdbc.sql("""
                    INSERT INTO agent_role (tenant, user_id, agent, role) VALUES (?, ?, ?, ?)
                    ON CONFLICT (tenant, user_id, agent) DO UPDATE SET role = EXCLUDED.role""")
                    .param(tenant).param(userId).param(agent).param(role).update();
        }
    }

    public List<Member> members(String tenant) {
        List<Member> out = new ArrayList<>();
        Map<String, Map<String, String>> roles = new LinkedHashMap<>();
        jdbc.sql("SELECT user_id, agent, role FROM agent_role WHERE tenant = ?").param(tenant).query(rs -> {
            roles.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>()).put(rs.getString(2), rs.getString(3));
        });
        jdbc.sql("""
                SELECT u.id, u.google_sub, u.email, u.name, u.picture, u.last_login_at, m.tenant_role
                FROM membership m JOIN app_user u ON u.id = m.user_id WHERE m.tenant = ? ORDER BY lower(u.email)""")
                .param(tenant).query(rs -> {
                    AppUser u = user(rs);
                    out.add(new Member(u, rs.getString("tenant_role"), roles.getOrDefault(u.id(), Map.of())));
                });
        return out;
    }

    /** Every agent named in the tenant's roles or default roles. */
    public List<String> agentsInUse(String tenant) {
        return jdbc.sql("""
                SELECT agent FROM agent_role WHERE tenant = ? UNION SELECT agent FROM tenant_default_role WHERE tenant = ?
                ORDER BY 1""").param(tenant).param(tenant).query(String.class).list();
    }

    // ---- invites ----

    public void invite(String tenant, String email, String tenantRole, String invitedBy) {
        jdbc.sql("""
                INSERT INTO invite (tenant, email, tenant_role, invited_by) VALUES (?, ?, ?, ?)
                ON CONFLICT (tenant, email) DO UPDATE SET tenant_role = EXCLUDED.tenant_role,
                    invited_by = EXCLUDED.invited_by, created_at = now()""")
                .param(tenant).param(Roles.lower(email)).param(tenantRole).param(invitedBy).update();
    }

    public List<Invite> invites(String tenant) {
        return jdbc.sql("""
                SELECT i.email, i.tenant_role, u.email AS by, i.created_at FROM invite i
                LEFT JOIN app_user u ON u.id = i.invited_by WHERE i.tenant = ? ORDER BY i.email""").param(tenant)
                .query((rs, n) -> new Invite(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getObject(4, OffsetDateTime.class))).list();
    }

    public void cancelInvite(String tenant, String email) {
        jdbc.sql("DELETE FROM invite WHERE tenant = ? AND email = ?").param(tenant).param(Roles.lower(email)).update();
    }

    /** Pending invites for this email, as (tenant, tenant name, role). */
    public List<Membership> invitesFor(String email) {
        return jdbc.sql("""
                SELECT i.tenant, t.name, i.tenant_role FROM invite i JOIN tenant t ON t.slug = i.tenant
                WHERE i.email = ? ORDER BY i.tenant""").param(Roles.lower(email))
                .query((rs, n) -> new Membership(rs.getString(1), rs.getString(2), rs.getString(3))).list();
    }

    /** The person accepts the invite of one tenant: membership with the invited role and the default roles. */
    @Transactional
    public boolean acceptInvite(String tenant, String userId, String email) {
        Optional<String> role = jdbc.sql("DELETE FROM invite WHERE tenant = ? AND email = ? RETURNING tenant_role")
                .param(tenant).param(Roles.lower(email)).query(String.class).optional();
        role.ifPresent(r -> join(tenant, userId, r));
        return role.isPresent();
    }

    public boolean hasInvite(String email) {
        return jdbc.sql("SELECT count(*) FROM invite WHERE email = ?").param(Roles.lower(email)).query(Long.class)
                .single() > 0;
    }

    // ---- Slack ----

    public Optional<String> workspaceTenant(String teamId) {
        return jdbc.sql("SELECT tenant FROM slack_workspace WHERE team_id = ?").param(teamId).query(String.class)
                .optional();
    }

    /**
     * Links a workspace Zer0 has not seen before to the default tenant, but only while that tenant has no workspace:
     * the first workspace seen claims it, any later unknown workspace stays unlinked. Returns the tenant, if linked.
     */
    @Transactional
    public Optional<String> claimWorkspace(String teamId, String defaultTenant) {
        Optional<String> known = workspaceTenant(teamId);
        if (known.isPresent()) {
            return known;
        }
        jdbc.sql("SELECT slug FROM tenant WHERE slug = ? FOR UPDATE").param(defaultTenant).query(String.class).optional();
        long taken = jdbc.sql("SELECT count(*) FROM slack_workspace WHERE tenant = ?").param(defaultTenant)
                .query(Long.class).single();
        if (taken > 0 || tenant(defaultTenant).isEmpty()) {
            return Optional.empty();
        }
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES (?, ?) ON CONFLICT DO NOTHING").param(teamId)
                .param(defaultTenant).update();
        return workspaceTenant(teamId);
    }

    public Optional<String> linkedUser(String teamId, String slackUserId) {
        return jdbc.sql("SELECT user_id FROM slack_user_link WHERE team_id = ? AND slack_user_id = ?").param(teamId)
                .param(slackUserId).query(String.class).optional();
    }

    /** A one-time Slack link code (valid {@code minutes}), bound to the workspace, the Slack user and their email. */
    public String issueSlackLinkCode(String teamId, String slackUserId, String slackEmail, int minutes) {
        String code = Secrets.token(32);
        jdbc.sql("DELETE FROM slack_link_code WHERE expires_at < now() - interval '1 day'").update();
        jdbc.sql("""
                INSERT INTO slack_link_code (code_hash, team_id, slack_user_id, slack_email, expires_at)
                VALUES (?, ?, ?, ?, now() + make_interval(mins => ?))""")
                .param(Secrets.sha256(code)).param(teamId).param(slackUserId).param(slackEmail.strip()).param(minutes)
                .update();
        return code;
    }

    /** A Slack link code as stored. */
    public record SlackLinkCode(String teamId, String slackUserId, String slackEmail) {}

    /** The code when it can still be used: unused and unexpired. */
    public Optional<SlackLinkCode> slackLinkCode(String code) {
        if (code == null || code.isEmpty() || code.length() > 200) {
            return Optional.empty();
        }
        return jdbc.sql("""
                SELECT team_id, slack_user_id, slack_email FROM slack_link_code
                WHERE code_hash = ? AND used_at IS NULL AND expires_at > now()""").param(Secrets.sha256(code))
                .query((rs, i) -> new SlackLinkCode(rs.getString(1), rs.getString(2), rs.getString(3))).optional();
    }

    /**
     * Uses the code (once) and links its Slack user to {@code userId}, only when the code is valid and its Slack
     * email equals {@code email} (the person's Google email). A code whose email does not match stays unused.
     */
    @Transactional
    public Optional<SlackLinkCode> redeemSlackLinkCode(String code, String userId, String email) {
        if (code == null || code.isEmpty() || code.length() > 200 || email == null) {
            return Optional.empty();
        }
        Optional<SlackLinkCode> used = jdbc.sql("""
                UPDATE slack_link_code SET used_at = now()
                WHERE code_hash = ? AND used_at IS NULL AND expires_at > now() AND lower(slack_email) = ?
                RETURNING team_id, slack_user_id, slack_email""").param(Secrets.sha256(code)).param(Roles.lower(email))
                .query((rs, i) -> new SlackLinkCode(rs.getString(1), rs.getString(2), rs.getString(3))).optional();
        used.ifPresent(c -> jdbc.sql("""
                INSERT INTO slack_user_link (team_id, slack_user_id, user_id) VALUES (?, ?, ?)
                ON CONFLICT (team_id, slack_user_id) DO UPDATE SET user_id = EXCLUDED.user_id, created_at = now()""")
                .param(c.teamId()).param(c.slackUserId()).param(userId).update());
        return used;
    }

    /**
     * Links the Slack user to {@code userId} unless they are linked already (an existing link is never changed
     * here). Returns the Zer0 user they are linked to afterwards.
     */
    public String linkSlackUser(String teamId, String slackUserId, String userId) {
        jdbc.sql("INSERT INTO slack_user_link (team_id, slack_user_id, user_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                .param(teamId).param(slackUserId).param(userId).update();
        return linkedUser(teamId, slackUserId).orElseThrow();
    }

    /** The person's linked Slack users in the workspace(s) of this tenant. */
    public List<SlackLink> slackLinksIn(String tenant, String userId) {
        return jdbc.sql("""
                SELECT l.team_id, l.slack_user_id, w.tenant FROM slack_user_link l
                JOIN slack_workspace w ON w.team_id = l.team_id WHERE l.user_id = ? AND w.tenant = ?
                ORDER BY l.team_id, l.slack_user_id""")
                .param(userId).param(tenant).query((rs, i) -> new SlackLink(rs.getString(1), rs.getString(2),
                        rs.getString(3))).list();
    }

    public List<SlackLink> links(String userId) {
        return jdbc.sql("""
                SELECT l.team_id, l.slack_user_id, w.tenant FROM slack_user_link l
                LEFT JOIN slack_workspace w ON w.team_id = l.team_id WHERE l.user_id = ? ORDER BY l.team_id""")
                .param(userId).query((rs, i) -> new SlackLink(rs.getString(1), rs.getString(2), rs.getString(3)))
                .list();
    }
}
