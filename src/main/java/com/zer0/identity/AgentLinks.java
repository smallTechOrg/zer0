package com.zer0.identity;

import com.zer0.config.Zer0Properties;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Agent links (contract v1.1 C.1, V7 {@code agent_link}): which agent (source, the calling OIDC client) may get
 * identities for which other agent (target) in a tenant, and with which scopes. No row or a disabled row = not
 * allowed. Every change writes one audit line {@code agent_link_change tenant source target before after by}.
 */
@Component
public class AgentLinks {

    private static final Logger log = LoggerFactory.getLogger(AgentLinks.class);

    /** One link. {@code updatedByEmail} is the email of whoever changed it last (null when unknown). */
    public record Link(String tenant, String source, String target, List<String> scopes, boolean enabled,
            String createdBy, OffsetDateTime createdAt, String updatedBy, String updatedByEmail,
            OffsetDateTime updatedAt) {

        /** The state as written in the audit log, e.g. {@code enabled[inbox0:invoices.read]}. */
        public String state() {
            return (enabled ? "enabled" : "disabled") + "[" + String.join(" ", scopes) + "]";
        }
    }

    /** The outcome of a change. */
    public enum Change { DONE, EXISTS, NOT_FOUND, INVALID }

    private final JdbcClient jdbc;
    private final Zer0Properties.Identity settings;

    private final com.zer0.agents.Agents registry;

    private final com.zer0.connections.GitHubSettings github;

    private final com.zer0.connections.GoogleConnections googleConnections;

    private final com.zer0.connections.GoogleWorkspace workspace;

    private final com.zer0.connections.FigmaConnections figma;

    private final com.zer0.connections.LinkedInConnections linkedin;

    public AgentLinks(JdbcClient jdbc, Zer0Properties props, com.zer0.agents.Agents registry,
            com.zer0.connections.GitHubSettings github, com.zer0.connections.GoogleConnections googleConnections,
            com.zer0.connections.GoogleWorkspace workspace, com.zer0.connections.FigmaConnections figma,
            com.zer0.connections.LinkedInConnections linkedin) {
        this.figma = figma;
        this.linkedin = linkedin;
        this.googleConnections = googleConnections;
        this.workspace = workspace;
        this.registry = registry;
        this.github = github;
        this.jdbc = jdbc;
        this.settings = props.identity();
    }

    /** ZER0_AGENT_LINK_SCOPES: the scopes each target agent offers. */
    public Map<String, List<String>> offeredScopes() {
        // ZER0_AGENT_LINK_SCOPES when set (local runs, tests); otherwise each agent's offers_scopes in the registry.
        // Plus github (SMA-202) when Zer0's GitHub App is configured: agents borrow Zer0's GitHub connection.
        Map<String, List<String>> fromSettings = settings.offeredScopes();
        Map<String, List<String>> out = new java.util.LinkedHashMap<>(
                fromSettings.isEmpty() ? registry.offeredScopes() : fromSettings);
        if (github != null && github.configured()) {
            out.put(com.zer0.connections.GitHubLending.TARGET, com.zer0.connections.GitHubLending.SCOPES);
        }
        if ((googleConnections != null && googleConnections.configured())
                || (workspace != null && workspace.configured())) {
            out.put(com.zer0.connections.GoogleLending.TARGET, com.zer0.connections.GoogleLending.SCOPES);
        }
        // Plus figma (C.6) when Figma connections can be stored (a connections key is set).
        if (figma != null && figma.configured()) {
            out.put(com.zer0.connections.FigmaLending.TARGET, com.zer0.connections.FigmaLending.SCOPES);
        }
        // Plus linkedin (C.7) when LinkedIn connections can be stored (a connections key is set).
        if (linkedin != null && linkedin.configured()) {
            out.put(com.zer0.connections.LinkedInLending.TARGET, com.zer0.connections.LinkedInLending.SCOPES);
        }
        return out;
    }

    private static final String COLUMNS = """
            l.tenant, l.source_agent, l.target_agent, l.scopes, l.enabled, l.created_by, l.created_at, l.updated_by,
            u.email, l.updated_at""";

    private static Link link(java.sql.ResultSet rs) throws java.sql.SQLException {
        String scopes = rs.getString(4);
        return new Link(rs.getString(1), rs.getString(2), rs.getString(3),
                scopes == null || scopes.isBlank() ? List.of() : List.of(scopes.strip().split("\\s+")), rs.getBoolean(5),
                rs.getString(6), rs.getObject(7, OffsetDateTime.class), rs.getString(8), rs.getString(9),
                rs.getObject(10, OffsetDateTime.class));
    }

    public Optional<Link> find(String tenant, String source, String target) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM agent_link l LEFT JOIN app_user u ON u.id = l.updated_by "
                + "WHERE l.tenant = ? AND l.source_agent = ? AND l.target_agent = ?")
                .param(tenant).param(source).param(target).query((rs, i) -> link(rs)).optional();
    }

    public List<Link> all(String tenant) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM agent_link l LEFT JOIN app_user u ON u.id = l.updated_by "
                + "WHERE l.tenant = ? ORDER BY l.source_agent, l.target_agent")
                .param(tenant).query((rs, i) -> link(rs)).list();
    }

    /** Adds a link, disabled and without scopes. EXISTS when there is one already; INVALID for bad names. */
    @Transactional
    public Change add(String tenant, String source, String target, String by) {
        if (!Roles.validAgentName(source) || !Roles.validAgentName(target) || source.equals(target)) {
            return Change.INVALID;
        }
        int n = jdbc.sql("""
                INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled, created_by, updated_by)
                VALUES (?, ?, ?, '', false, ?, ?) ON CONFLICT DO NOTHING""")
                .param(tenant).param(source).param(target).param(by).param(by).update();
        if (n == 0) {
            return Change.EXISTS;
        }
        audit(tenant, source, target, "none", find(tenant, source, target).orElseThrow().state(), by);
        return Change.DONE;
    }

    /** Enables or disables a link. */
    @Transactional
    public Change setEnabled(String tenant, String source, String target, boolean enabled, String by) {
        Optional<Link> before = lock(tenant, source, target);
        if (before.isEmpty()) {
            return Change.NOT_FOUND;
        }
        jdbc.sql("""
                UPDATE agent_link SET enabled = ?, updated_by = ?, updated_at = now()
                WHERE tenant = ? AND source_agent = ? AND target_agent = ?""")
                .param(enabled).param(by).param(tenant).param(source).param(target).update();
        audit(tenant, source, target, before.get().state(), find(tenant, source, target).orElseThrow().state(), by);
        return Change.DONE;
    }

    /**
     * Sets the link's scopes. Only scopes the target offers (ZER0_AGENT_LINK_SCOPES) are accepted: anything else makes
     * the whole change INVALID.
     */
    @Transactional
    public Change setScopes(String tenant, String source, String target, List<String> scopes, String by) {
        List<String> offered = offeredScopes().getOrDefault(target, List.of());
        if (!offered.containsAll(scopes)) {
            return Change.INVALID;
        }
        Optional<Link> before = lock(tenant, source, target);
        if (before.isEmpty()) {
            return Change.NOT_FOUND;
        }
        // Kept in the order the target offers them.
        String value = String.join(" ", offered.stream().filter(scopes::contains).toList());
        jdbc.sql("""
                UPDATE agent_link SET scopes = ?, updated_by = ?, updated_at = now()
                WHERE tenant = ? AND source_agent = ? AND target_agent = ?""")
                .param(value).param(by).param(tenant).param(source).param(target).update();
        audit(tenant, source, target, before.get().state(), find(tenant, source, target).orElseThrow().state(), by);
        return Change.DONE;
    }

    private Optional<Link> lock(String tenant, String source, String target) {
        jdbc.sql("SELECT 1 FROM agent_link WHERE tenant = ? AND source_agent = ? AND target_agent = ? FOR UPDATE")
                .param(tenant).param(source).param(target).query(Integer.class).optional();
        return find(tenant, source, target);
    }

    private static void audit(String tenant, String source, String target, String before, String after, String by) {
        log.info("agent_link_change tenant={} source={} target={} before={} after={} by={}", tenant, source, target,
                before, after, by);
    }

    /** Splits a space-separated scope parameter. */
    public static List<String> scopes(String value) {
        return value == null || value.isBlank() ? List.of()
                : Arrays.stream(value.strip().split("\\s+")).distinct().toList();
    }
}
