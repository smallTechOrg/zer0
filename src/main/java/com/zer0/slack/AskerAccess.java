package com.zer0.slack;

import com.zer0.config.Zer0Properties;
import com.zer0.identity.Directory;
import com.zer0.identity.IdentityTokens;
import com.zer0.identity.Roles;
import com.zer0.mcp.AgentRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Who is asking in Slack, as Zer0 sees it: the workspace's tenant, the Zer0 user linked to the Slack user (linked by
 * Slack profile email on first sight), and their role per agent. Decides which agents are offered to the model and
 * mints the X-Zer0-Identity token for each agent call.
 *
 * <p>Rollout: until a tenant has its first owner (ZER0_BOOTSTRAP_OWNERS), the legacy per-agent Slack lists
 * (ZER0_AGENT_USERS_&lt;NAME&gt;, unset = everyone) still decide for that tenant, and an identity header is sent only
 * for an agent the person already has a role for. Once it has an owner, roles decide.
 */
@Component
public class AskerAccess {

    private static final Logger log = LoggerFactory.getLogger(AskerAccess.class);
    static final Duration LOOKUP_AGAIN_AFTER = Duration.ofMinutes(10);
    static final Duration HINT_EVERY = Duration.ofHours(12);

    /**
     * The person asking. {@code tenant} is null for a workspace that belongs to no tenant; {@code user} is null when
     * no Zer0 account could be linked; {@code roles} maps agent to role in that tenant.
     */
    public record Asker(String teamId, String slackUserId, String tenant, Directory.AppUser user,
            Map<String, String> roles, boolean legacy) {

        /** True when this person should be told to sign in to Zer0 once. */
        public boolean needsSignIn() {
            return !legacy && tenant != null && (user == null || !user.signedIn());
        }
    }

    private final Directory directory;
    private final SlackApi slack;
    private final AgentRegistry agents;
    private final IdentityTokens tokens;
    private final Zer0Properties.Identity settings;
    private final Clock clock;
    private final Map<String, Instant> lookedUp = new ConcurrentHashMap<>();
    private final Map<String, Instant> hinted = new ConcurrentHashMap<>();

    @Autowired
    public AskerAccess(Directory directory, SlackApi slack, AgentRegistry agents, IdentityTokens tokens,
            Zer0Properties props) {
        this(directory, slack, agents, tokens, props.identity(), Clock.systemUTC());
    }

    AskerAccess(Directory directory, SlackApi slack, AgentRegistry agents, IdentityTokens tokens,
            Zer0Properties.Identity settings, Clock clock) {
        this.directory = directory;
        this.slack = slack;
        this.agents = agents;
        this.tokens = tokens;
        this.settings = settings;
        this.clock = clock;
    }

    public Asker resolve(String teamId, String slackUserId) {
        String tenant = tenantOf(teamId);
        if (tenant == null || slackUserId == null) {
            return new Asker(teamId, slackUserId, tenant, null, Map.of(), false);
        }
        boolean legacy = !directory.hasOwner(tenant);
        Directory.AppUser user = null;
        try {
            user = linkedUser(teamId == null ? "" : teamId, slackUserId, tenant).orElse(null);
        } catch (RuntimeException e) {
            log.warn("Slack user could not be linked: team={} user={} error={}", teamId, slackUserId, e.getMessage());
        }
        Map<String, String> roles = user == null ? Map.of() : directory.agentRoles(tenant, user.id());
        return new Asker(teamId, slackUserId, tenant, user, roles, legacy);
    }

    /** The workspace's tenant: its link, or the default tenant for the first workspace seen (or no team id). */
    private String tenantOf(String teamId) {
        if (teamId == null || teamId.isBlank()) {
            return directory.tenant(settings.tenant()).map(Directory.Tenant::slug).orElse(null);
        }
        return directory.claimWorkspace(teamId, settings.tenant()).orElse(null);
    }

    /**
     * The Zer0 user for this Slack user: the stored link, or one found by Slack profile email (users.info needs
     * users:read.email). Someone whose email is in the tenant's auto-join domain or has a pending invite gets an
     * account (not yet signed in) with the tenant's default roles. Lookups that find nobody are retried after 10 min.
     */
    private Optional<Directory.AppUser> linkedUser(String teamId, String slackUserId, String tenant) {
        Optional<String> linked = directory.linkedUser(teamId, slackUserId);
        if (linked.isPresent()) {
            // Linked before: membership is whatever the admins made of it since (no re-joining by domain).
            return directory.user(linked.get());
        }
        String key = teamId + "/" + slackUserId;
        Instant last = lookedUp.get(key);
        if (last != null && Duration.between(last, clock.instant()).compareTo(LOOKUP_AGAIN_AFTER) < 0) {
            return Optional.empty();
        }
        lookedUp.put(key, clock.instant());
        SlackApi.User profile = slack.user(slackUserId);
        if (profile.bot() || profile.deleted() || profile.email() == null || !profile.email().contains("@")) {
            return Optional.empty();
        }
        String email = profile.email().strip();
        Optional<Directory.AppUser> user = directory.userByEmail(email);
        if (user.isEmpty() && (inDomain(tenant, email) || directory.hasInvite(email))) {
            user = Optional.of(directory.createUser(null, email, profile.name(), null));
            log.info("Slack user {} has a new Zer0 account {} (not signed in yet)", slackUserId, user.get().id());
        }
        if (user.isEmpty()) {
            return Optional.empty();
        }
        directory.acceptInvites(user.get().id(), email);
        if (!user.get().signedIn()) {
            // Not signed in with Google yet: the Slack email stands in for the first sign-in's domain auto-join.
            joinByDomain(tenant, user.get(), email);
        }
        directory.link(teamId, slackUserId, user.get().id());
        lookedUp.remove(key);
        log.info("Slack user {} linked to Zer0 user {}", slackUserId, user.get().id());
        return user;
    }

    private void joinByDomain(String tenant, Directory.AppUser user, String email) {
        if (inDomain(tenant, email) && directory.join(tenant, user.id(), "member")) {
            log.info("Zer0 user {} joined tenant {} by Slack email domain", user.id(), tenant);
        }
    }

    private boolean inDomain(String tenant, String email) {
        String domain = directory.tenant(tenant).map(Directory.Tenant::googleDomain).orElse(null);
        return domain != null && email != null && Roles.lower(email).endsWith("@" + domain);
    }

    /** The configured agents this person may use: by role (at least viewer), or by the legacy lists. */
    public Set<String> agents(Asker asker) {
        Set<String> out = new LinkedHashSet<>();
        if (asker.tenant() == null) {
            return out;
        }
        for (String name : agents.servers()) {
            boolean allowed = asker.legacy() ? agents.allowed(name, asker.slackUserId())
                    : Roles.atLeast(asker.roles().get(name), "viewer");
            if (allowed) {
                out.add(name);
            }
        }
        return out;
    }

    /** The X-Zer0-Identity token for one call to {@code agent}, or null when the person has no role for it. */
    public String identity(Asker asker, String agent) {
        if (asker == null || asker.user() == null || asker.tenant() == null) {
            return null;
        }
        String role = asker.roles().get(agent);
        if (role == null) {
            return null;
        }
        return tokens.forAgentCall(agent, asker.user(), asker.tenant(), role, asker.slackUserId());
    }

    public Function<String, String> identities(Asker asker) {
        return agent -> identity(asker, agent);
    }

    /** True at most once every 12 hours per person: whether to show the sign-in hint now. */
    public boolean shouldHint(Asker asker) {
        if (!asker.needsSignIn()) {
            return false;
        }
        String key = asker.teamId() + "/" + asker.slackUserId();
        Instant now = clock.instant();
        Instant last = hinted.get(key);
        if (last != null && Duration.between(last, now).compareTo(HINT_EVERY) < 0) {
            return false;
        }
        hinted.put(key, now);
        return true;
    }

    public String hint() {
        return "To use the Zer0 agents your team gave you access to, sign in once at <" + settings.issuer()
                + "/login|Zer0> with your Google account. That links your Slack account.";
    }
}
