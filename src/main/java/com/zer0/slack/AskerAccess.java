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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Who is asking in Slack, as Zer0 sees it: the workspace's tenant, the Zer0 user the Slack user has linked (through
 * the one-time link Zer0 sends, confirmed after a Google sign-in with the same email, or by an owner's
 * {@link SlackMembers} run), and their role per
 * agent. Decides which agents are offered to the model and mints the X-Zer0-Identity token for each agent call.
 *
 * <p>Every question checks the Slack profile (users.info): the user must belong to the event's workspace and must
 * not be a guest or a Slack Connect user from another organisation, or they get nothing. A Slack email alone never
 * makes anyone a Zer0 user: an unlinked user whose email is in the tenant's domain, unknown to Zer0 and never removed
 * from the tenant, gets only the tenant's default member roles, under a pseudo subject {@code slack:<team>:<user>}.
 *
 * <p>Modes per tenant: LEGACY until it has ever had an owner (the per-agent Slack lists ZER0_AGENT_USERS_&lt;NAME&gt;
 * decide; identity only where a role exists), ROLES while it has an owner, LOCKED when it had owners and has none
 * left (no agents at all).
 */
@Component
public class AskerAccess {

    private static final Logger log = LoggerFactory.getLogger(AskerAccess.class);
    static final Duration HINT_EVERY = Duration.ofHours(1);
    static final int LINK_CODE_MINUTES = 60;

    public enum Mode { NONE, LEGACY, ROLES, LOCKED }

    /**
     * The person asking. {@code user}: the linked Zer0 user, or null. {@code slackEmail}: their Slack profile email
     * when the profile checked out (else null). {@code unlinkedDomainMember}: not linked, but in the tenant's domain,
     * so {@code roles} are the tenant's default roles. {@code verified}: the Slack profile passed the checks.
     */
    public record Asker(String teamId, String slackUserId, String tenant, Mode mode, Directory.AppUser user,
            String slackEmail, String slackName, boolean unlinkedDomainMember, boolean verified,
            Map<String, String> roles) {

        /** Whether this person should be sent a link to connect their Slack user to their Zer0 account. */
        public boolean needsLink() {
            return mode == Mode.ROLES && verified && user == null && slackEmail != null;
        }

        /** True when roles decide (not the legacy lists): a call without identity must then not be made. */
        public boolean enforced() {
            return mode != Mode.LEGACY;
        }

        public boolean legacy() {
            return mode == Mode.LEGACY;
        }
    }

    /**
     * Who is asking, for the model (SMA-234): the linked Zer0 account's name and email, else the Slack profile's (only
     * when the profile checked out), and the Slack user id.
     */
    public static AgentRegistry.Asker describe(Asker asker) {
        if (asker == null) {
            return null;
        }
        Directory.AppUser u = asker.user();
        String name = u != null && u.name() != null && !u.name().isBlank() ? u.name()
                : asker.verified() ? asker.slackName() : null;
        String email = u != null && u.email() != null ? u.email() : asker.verified() ? asker.slackEmail() : null;
        return new AgentRegistry.Asker(name, email, asker.slackUserId());
    }

    private final Directory directory;
    private final SlackApi slack;
    private final AgentRegistry agents;
    private final IdentityTokens tokens;
    private final Zer0Properties.Identity settings;
    private final Clock clock;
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
            return new Asker(teamId, slackUserId, tenant, Mode.NONE, null, null, null, false, false, Map.of());
        }
        Mode mode = !directory.hadOwner(tenant) ? Mode.LEGACY : directory.hasOwner(tenant) ? Mode.ROLES : Mode.LOCKED;
        SlackApi.User profile;
        try {
            profile = slack.user(slackUserId);
        } catch (RuntimeException e) {
            log.warn("Slack profile not available, no identity: team={} user={} error={}", teamId, slackUserId,
                    e.getMessage());
            profile = null;
        }
        String team = teamId != null ? teamId : profile == null ? null : profile.teamId();
        boolean verified = profile != null && !profile.bot() && !profile.deleted() && !profile.guest()
                && team != null && team.equals(profile.teamId());
        if (!verified || mode == Mode.LOCKED) {
            if (profile != null && !verified) {
                log.info("Slack user {} gets no identity: guest, other workspace, bot or deleted", slackUserId);
            }
            return new Asker(team, slackUserId, tenant, mode, null, null, null, false, verified, Map.of());
        }
        String email = profile.email() == null || !profile.email().contains("@") ? null : profile.email().strip();
        Directory.AppUser user = directory.linkedUser(team, slackUserId).flatMap(directory::user).orElse(null);
        if (user != null) {
            return new Asker(team, slackUserId, tenant, mode, user, email, profile.name(), false, true,
                    directory.agentRoles(tenant, user.id()));
        }
        // Default roles only for an email Zer0 has never seen: if a Zer0 account has it, that account's membership
        // decides once the Slack user links (a removed or downgraded person gets nothing here), and an email an
        // admin removed from the tenant never gets them back this way.
        boolean domainMember = inDomain(tenant, email) && directory.userByEmail(email).isEmpty()
                && !directory.removedEmail(tenant, email);
        return new Asker(team, slackUserId, tenant, mode, null, email, profile.name(), domainMember, true,
                domainMember ? directory.defaultRoles(tenant) : Map.of());
    }

    /** The workspace's tenant: its link, or the default tenant for the first workspace seen (or no team id). */
    private String tenantOf(String teamId) {
        if (teamId == null || teamId.isBlank()) {
            return directory.tenant(settings.tenant()).map(Directory.Tenant::slug).orElse(null);
        }
        return directory.claimWorkspace(teamId, settings.tenant()).orElse(null);
    }

    private boolean inDomain(String tenant, String email) {
        String domain = directory.tenant(tenant).map(Directory.Tenant::googleDomain).orElse(null);
        return domain != null && email != null && Roles.lower(email).endsWith("@" + domain);
    }

    /** The configured agents this person may use: by role (at least viewer), or by the legacy lists. */
    public Set<String> agents(Asker asker) {
        Set<String> out = new LinkedHashSet<>();
        if (asker.mode() == Mode.NONE || asker.mode() == Mode.LOCKED) {
            return out;
        }
        for (String name : agents.servers()) {
            boolean allowed = asker.legacy() ? agents.allowed(name, asker.slackUserId())
                    : asker.verified() && Roles.atLeast(asker.roles().get(name), "viewer");
            if (allowed) {
                out.add(name);
            }
        }
        return out;
    }

    /** The X-Zer0-Identity token for one call to {@code agent}, or null when the person has no role for it. */
    public String identity(Asker asker, String agent) {
        if (asker == null || asker.tenant() == null || !asker.verified()
                || asker.mode() == Mode.NONE || asker.mode() == Mode.LOCKED) {
            return null;
        }
        String role = asker.roles().get(agent);
        if (role == null) {
            return null;
        }
        if (asker.user() != null) {
            return tokens.forAgentCall(agent, asker.user(), asker.tenant(), role, asker.slackUserId());
        }
        if (asker.unlinkedDomainMember()) {
            return tokens.forUnlinkedSlackUser(agent, asker.teamId(), asker.slackUserId(), asker.slackEmail(),
                    asker.slackName(), asker.tenant(), role);
        }
        return null;
    }

    public Function<String, String> identities(Asker asker) {
        return agent -> identity(asker, agent);
    }

    /**
     * The hint with a fresh one-time link, at most once an hour per person, or null. The link is shown only to them
     * (ephemeral) and works once, for 60 minutes, for a Google account with the same email as their Slack profile.
     */
    public String linkHint(Asker asker) {
        if (!asker.needsLink()) {
            return null;
        }
        String key = asker.teamId() + "/" + asker.slackUserId();
        Instant now = clock.instant();
        Instant last = hinted.get(key);
        if (last != null && Duration.between(last, now).compareTo(HINT_EVERY) < 0) {
            return null;
        }
        hinted.put(key, now);
        String code = directory.issueSlackLinkCode(asker.teamId(), asker.slackUserId(), asker.slackEmail(),
                LINK_CODE_MINUTES);
        return "To use the Zer0 agents your team gave you access to, link your Slack account once: open <"
                + settings.issuer() + "/link/slack?code=" + code + "|this link> (it works once, for an hour) and "
                + "sign in with the Google account of " + asker.slackEmail() + ".";
    }
}
