package com.zer0.identity;

import com.nimbusds.jwt.JWTClaimsSet;
import com.zer0.config.Zer0Properties;
import com.zer0.connections.Connections;
import com.zer0.connections.FigmaConnections;
import com.zer0.connections.FigmaLending;
import com.zer0.connections.GitHubApp;
import com.zer0.connections.GitHubLending;
import com.zer0.connections.GoogleConnections;
import com.zer0.connections.LinkedInConnections;
import com.zer0.connections.LinkedInLending;
import com.zer0.connections.GoogleLending;
import com.zer0.identity.Directory.AppUser;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The token-exchange grant (RFC 8693, identity contract v1.1 C.1) for an authenticated client (the calling agent):
 * <ol>
 *   <li><b>jwt → delegation</b>: the person's ID token (has {@code nonce}; 12 h) or MCP identity token (no
 *   {@code nonce}; 30 min) issued to this client becomes an opaque {@code z0d_} delegation. Each subject {@code jti}
 *   works once.</li>
 *   <li><b>jwt or delegation → identity</b> for {@code audience}: an X-Zer0-Identity with {@code act} and
 *   {@code scope}, at most 300 s and never past the subject's (delegation's) expiry.</li>
 * </ol>
 * <li><b>mailbox → Google access token</b> (SMA-235): an agent's background job (nobody asking) names a mailbox by
 * email; Zer0 lends Google access as that person when they are in the tenant whose Google domain the email is in,
 * hold a role on this agent, and the agent link → google allows the scopes. The same subject selects the tenant for
 * a Figma (C.6) or LinkedIn (C.7) access token. Nothing else accepts this subject.</li>
 * Every rule is checked again on each exchange (membership, roles on both agents, the enabled agent link and its
 * scopes), in one transaction. Each exchange writes one log line
 * {@code token_exchange client sub tenant audience scope decision reason}; never a token.
 */
@Service
public class TokenExchange {

    private static final Logger log = LoggerFactory.getLogger(TokenExchange.class);

    public static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:token-exchange";
    public static final String TYPE_JWT = "urn:ietf:params:oauth:token-type:jwt";
    public static final String TYPE_DELEGATION = "urn:zer0:params:oauth:token-type:delegation";
    /** A connection's access token (SMA-202): audience {@code github} gives a GitHub installation token. */
    public static final String TYPE_ACCESS_TOKEN = "urn:ietf:params:oauth:token-type:access_token";
    /** A mailbox named by email, for an agent's background job (SMA-235): only for a Google access token. */
    public static final String TYPE_MAILBOX = "urn:zer0:params:oauth:token-type:mailbox";

    /** The form parameters of the grant (each at most once, from the request body). */
    public record Request(String subjectToken, String subjectTokenType, String requestedTokenType, String audience,
            String scope) {}

    /** The HTTP answer: status and JSON body (an RFC 8693 response or {@code {"error","error_description"}}). */
    public record Outcome(HttpStatus status, Map<String, Object> body) {

        public boolean ok() {
            return status == HttpStatus.OK;
        }
    }

    /** The person the subject token stands for. */
    private record Subject(String userId, String tenant, Instant expiresAt, String slackUserId, String jti,
            String source) {}

    private static final class Refusal extends RuntimeException {
        final String error;
        final String reason;

        Refusal(String error, String reason, String description) {
            super(description, null, false, false);
            this.error = error;
            this.reason = reason;
        }
    }

    private final IdentityTokens tokens;
    private final Delegations delegations;
    private final Directory directory;
    private final AgentLinks links;
    private final Zer0Properties.Identity settings;
    private final Connections connections;
    private final GitHubApp github;
    private final GoogleConnections googleConnections;
    private final com.zer0.connections.GoogleWorkspace workspace;
    private final FigmaConnections figma;
    private final LinkedInConnections linkedin;

    public TokenExchange(IdentityTokens tokens, Delegations delegations, Directory directory, AgentLinks links,
            Zer0Properties props, Connections connections, GitHubApp github, GoogleConnections googleConnections,
            com.zer0.connections.GoogleWorkspace workspace, FigmaConnections figma, LinkedInConnections linkedin) {
        this.figma = figma;
        this.linkedin = linkedin;
        this.googleConnections = googleConnections;
        this.workspace = workspace;
        this.tokens = tokens;
        this.delegations = delegations;
        this.directory = directory;
        this.links = links;
        this.settings = props.identity();
        this.connections = connections;
        this.github = github;
    }

    /** Runs the exchange for {@code clientId}, which has already authenticated (client_secret_basic). */
    @Transactional
    public Outcome exchange(String clientId, Request req) {
        String[] who = {null, null}; // sub, tenant: for the log line
        try {
            String requested = req.requestedTokenType() == null ? TYPE_JWT : req.requestedTokenType();
            checkRequest(req, requested);
            Subject subject = TYPE_DELEGATION.equals(req.subjectTokenType()) ? delegation(clientId, req.subjectToken())
                    : TYPE_MAILBOX.equals(req.subjectTokenType()) ? mailbox(req.subjectToken())
                    : jwt(clientId, req.subjectToken());
            who[0] = subject.userId();
            who[1] = subject.tenant();
            AppUser person = directory.user(subject.userId())
                    .orElseThrow(() -> new Refusal("invalid_grant", "unknown_person", "The person is not known to Zer0."));
            String name = display(person);
            if (directory.tenantRole(subject.tenant(), person.id()).isEmpty()) {
                throw new Refusal("invalid_grant", "not_member", name + " is not a member of " + subject.tenant() + ".");
            }
            Map<String, String> roles = directory.agentRoles(subject.tenant(), person.id());
            if (!Roles.atLeast(roles.get(clientId), "viewer")) {
                throw new Refusal("invalid_grant", "no_role_source",
                        name + " has no access to " + clientId + " in " + subject.tenant() + ".");
            }
            boolean google = GoogleLending.TARGET.equals(req.audience());
            boolean figmaTarget = FigmaLending.TARGET.equals(req.audience());
            boolean linkedinTarget = LinkedInLending.TARGET.equals(req.audience());
            boolean background = "mailbox".equals(subject.source());
            Outcome outcome = TYPE_DELEGATION.equals(requested) ? issueDelegation(clientId, subject)
                    : TYPE_ACCESS_TOKEN.equals(requested) && google ? issueGoogle(clientId, subject, name, roles, req)
                    : TYPE_ACCESS_TOKEN.equals(requested) && figmaTarget ? issueFigma(clientId, subject, req)
                    : TYPE_ACCESS_TOKEN.equals(requested) && linkedinTarget
                            ? issueLinkedIn(clientId, subject, name, roles, req)
                    : TYPE_ACCESS_TOKEN.equals(requested) ? issueGitHub(clientId, subject, name, roles, req)
                    : issueIdentity(clientId, subject, person, name, roles, req);
            logLine(clientId, who, req, "allow", TYPE_DELEGATION.equals(requested) ? "delegation"
                    : TYPE_ACCESS_TOKEN.equals(requested) ? (google ? background ? "google_token_background"
                            : "google_token" : figmaTarget ? background ? "figma_token_background" : "figma_token"
                            : linkedinTarget ? background ? "linkedin_token_background" : "linkedin_token"
                            : "github_token") : "identity");
            return outcome;
        } catch (Refusal r) {
            logLine(clientId, who, req, "deny", r.reason);
            return error(r.error, r.getMessage());
        }
    }

    private static void checkRequest(Request req, String requested) {
        if (req.subjectToken() == null || req.subjectToken().isBlank()) {
            throw new Refusal("invalid_request", "missing_subject", "subject_token is required.");
        }
        if (req.subjectTokenType() == null) {
            throw new Refusal("invalid_request", "missing_subject_type", "subject_token_type is required.");
        }
        if (!TYPE_JWT.equals(req.subjectTokenType()) && !TYPE_DELEGATION.equals(req.subjectTokenType())
                && !TYPE_MAILBOX.equals(req.subjectTokenType())) {
            throw new Refusal("invalid_request", "bad_subject_type", "subject_token_type must be " + TYPE_JWT + ", "
                    + TYPE_DELEGATION + " or " + TYPE_MAILBOX + ".");
        }
        if (TYPE_MAILBOX.equals(req.subjectTokenType()) && (!TYPE_ACCESS_TOKEN.equals(requested)
                || !(GoogleLending.TARGET.equals(req.audience()) || FigmaLending.TARGET.equals(req.audience())
                        || LinkedInLending.TARGET.equals(req.audience())))) {
            throw new Refusal("invalid_request", "bad_combination", "A mailbox subject is only for a Google, Figma or "
                    + "LinkedIn access token: requested_token_type " + TYPE_ACCESS_TOKEN + ", audience "
                    + GoogleLending.TARGET + ", " + FigmaLending.TARGET + " or " + LinkedInLending.TARGET + ".");
        }
        if (!TYPE_JWT.equals(requested) && !TYPE_DELEGATION.equals(requested) && !TYPE_ACCESS_TOKEN.equals(requested)) {
            throw new Refusal("invalid_request", "bad_requested_type", "requested_token_type must be " + TYPE_JWT
                    + ", " + TYPE_DELEGATION + " or " + TYPE_ACCESS_TOKEN + ".");
        }
        boolean connection = GitHubLending.TARGET.equals(req.audience()) || GoogleLending.TARGET.equals(req.audience())
                || FigmaLending.TARGET.equals(req.audience()) || LinkedInLending.TARGET.equals(req.audience());
        if (TYPE_ACCESS_TOKEN.equals(requested) != connection) {
            throw new Refusal("invalid_request", "bad_combination", "An access token is issued only for audience "
                    + GitHubLending.TARGET + ", " + GoogleLending.TARGET + ", " + FigmaLending.TARGET + " or "
                    + LinkedInLending.TARGET
                    + ", and those audiences give only an access token.");
        }
        if (TYPE_DELEGATION.equals(requested)) {
            if (TYPE_DELEGATION.equals(req.subjectTokenType())) {
                throw new Refusal("invalid_request", "bad_combination",
                        "A delegation cannot be exchanged for another delegation.");
            }
            if (req.audience() != null) {
                throw new Refusal("invalid_request", "bad_combination",
                        "audience is not allowed when requesting a delegation.");
            }
        } else {
            if (req.audience() == null || req.audience().isBlank()) {
                throw new Refusal("invalid_request", "missing_audience", "audience is required to get an identity.");
            }
            if (req.scope() == null || req.scope().isBlank()) {
                throw new Refusal("invalid_request", "missing_scope", "scope is required to get an identity.");
            }
        }
    }

    /**
     * A mailbox for a background job (SMA-235): a known person with that email, in exactly one tenant whose verified
     * Google domain is the email's domain. Membership, the role on the calling agent, the link and its scopes are
     * checked by the caller as for any subject.
     */
    private Subject mailbox(String email) {
        String address = email.strip().toLowerCase(java.util.Locale.ROOT);
        int at = address.lastIndexOf('@');
        if (at <= 0 || at == address.length() - 1 || address.length() > 254) {
            throw new Refusal("invalid_grant", "bad_mailbox", "The subject must be one email address.");
        }
        String domain = address.substring(at + 1);
        AppUser person = directory.userByEmail(address)
                .orElseThrow(() -> new Refusal("invalid_grant", "unknown_person", address + " is not known to Zer0."));
        List<String> tenants = directory.memberships(person.id()).stream().map(Directory.Membership::tenant)
                .filter(t -> directory.tenant(t).map(Directory.Tenant::googleDomain)
                        .map(d -> d.equalsIgnoreCase(domain)).orElse(false))
                .toList();
        if (tenants.size() != 1) {
            throw new Refusal("invalid_grant", "no_tenant_for_mailbox", address
                    + " is not in exactly one Zer0 tenant with Google domain " + domain + ".");
        }
        return new Subject(person.id(), tenants.get(0), tokens.clock().instant().plus(Duration.ofMinutes(5)), null,
                null, "mailbox");
    }

    /** A subject JWT: Zer0's own ID token or identity token, issued to this client, unexpired, for a linked person. */
    private Subject jwt(String clientId, String token) {
        JWTClaimsSet c = tokens.verifyOwn(token).orElseThrow(() -> new Refusal("invalid_grant", "bad_subject",
                "The subject token is not a valid Zer0 token."));
        Instant now = tokens.clock().instant();
        if (c.getExpirationTime() == null || !c.getExpirationTime().toInstant().isAfter(now)) {
            throw new Refusal("invalid_grant", "subject_expired", "The subject token has expired.");
        }
        if (c.getAudience() == null || c.getAudience().size() != 1 || !clientId.equals(c.getAudience().get(0))) {
            throw new Refusal("invalid_grant", "wrong_audience", "The subject token was not issued to " + clientId + ".");
        }
        if (c.getClaim("act") != null) {
            throw new Refusal("invalid_grant", "subject_has_act",
                    "The subject token was issued to an agent acting for the person and cannot be passed on.");
        }
        String sub = c.getSubject();
        if (sub == null || sub.startsWith("slack:") || Boolean.FALSE.equals(c.getClaim("linked"))) {
            throw new Refusal("invalid_grant", "unlinked_subject", "This Slack user has not linked a Zer0 account, so "
                    + "no agent can act for them. They can link it from the message Zer0 sends in Slack.");
        }
        String tenant = string(c, "tenant");
        String nonce = string(c, "nonce");
        String typ = string(c, "typ");
        String source;
        if (IdentityTokens.TYP.equals(typ) && nonce == null) {
            source = Delegations.SOURCE_IDENTITY;
        } else if (typ == null && nonce != null) {
            source = Delegations.SOURCE_ID_TOKEN;
        } else {
            throw new Refusal("invalid_grant", "bad_subject_kind",
                    "The subject token is neither an ID token nor a Zer0 identity token.");
        }
        if (tenant == null || c.getJWTID() == null) {
            throw new Refusal("invalid_grant", "bad_subject", "The subject token is not a valid Zer0 token.");
        }
        return new Subject(sub, tenant, c.getExpirationTime().toInstant(), string(c, "slack_user_id"), c.getJWTID(),
                source);
    }

    private Subject delegation(String clientId, String token) {
        Delegations.Grant g = delegations.active(token, clientId).orElseThrow(() -> new Refusal("invalid_grant",
                "delegation_invalid", "The delegation has expired or was revoked. Sign in again."));
        return new Subject(g.userId(), g.tenant(), g.expiresAt(), g.slackUserId(), null, g.source());
    }

    private Outcome issueDelegation(String clientId, Subject s) {
        Duration ttl = Delegations.SOURCE_ID_TOKEN.equals(s.source()) ? settings.delegationTtlFromSignIn()
                : settings.delegationTtlFromIdentity();
        Delegations.Issued issued = delegations.issue(clientId, s.userId(), s.tenant(), s.jti(), s.source(), ttl,
                s.slackUserId()).orElseThrow(() -> new Refusal("invalid_grant", "subject_reused",
                        "The subject token has already been exchanged."));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", issued.token());
        body.put("issued_token_type", TYPE_DELEGATION);
        body.put("token_type", "N_A");
        body.put("expires_in", Math.max(1, Duration.between(tokens.clock().instant(), issued.expiresAt()).toSeconds()));
        return new Outcome(HttpStatus.OK, body);
    }

    private Outcome issueIdentity(String clientId, Subject s, AppUser person, String name, Map<String, String> roles,
            Request req) {
        String target = req.audience().strip();
        String linkRefused = clientId + " is not allowed to call " + target + " in " + s.tenant()
                + ". Ask a Zer0 admin to enable the agent link.";
        if (!Roles.validAgentName(target) || target.equals(clientId)) {
            throw new Refusal("invalid_target", "no_link", linkRefused);
        }
        Optional<AgentLinks.Link> link = links.find(s.tenant(), clientId, target);
        if (link.isEmpty()) {
            throw new Refusal("invalid_target", "no_link", linkRefused);
        }
        if (!link.get().enabled()) {
            throw new Refusal("invalid_target", "link_disabled", linkRefused);
        }
        List<String> requested = AgentLinks.scopes(req.scope());
        for (String scope : requested) {
            if (!link.get().scopes().contains(scope)) {
                throw new Refusal("invalid_scope", "scope_not_allowed",
                        "Scope " + scope + " is not allowed for " + clientId + " → " + target + ".");
            }
        }
        String targetRole = roles.get(target);
        if (!Roles.atLeast(targetRole, "viewer")) {
            throw new Refusal("invalid_target", "no_role_target",
                    name + " has no access to " + target + " in " + s.tenant() + ".");
        }
        Instant now = tokens.clock().instant();
        if (!s.expiresAt().isAfter(now)) {
            throw new Refusal("invalid_grant", "subject_expired", "The subject token has expired.");
        }
        String scope = String.join(" ", requested);
        IdentityTokens.Minted minted = tokens.mintDelegated(person, s.tenant(), target, targetRole, clientId, scope,
                s.expiresAt(), s.slackUserId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", minted.token());
        body.put("issued_token_type", TYPE_JWT);
        body.put("token_type", "N_A");
        body.put("expires_in", Math.max(1, Duration.between(now, minted.expiresAt()).toSeconds()));
        body.put("scope", scope);
        return new Outcome(HttpStatus.OK, body);
    }

    /**
     * A GitHub installation token for the tenant's GitHub connection (SMA-202), narrowed to the granted scopes. Rules
     * on every exchange: the enabled link (client → github) allows every scope; writes need the editor role on the
     * calling agent; the tenant has connected GitHub. GitHub sets the expiry (at most one hour).
     */
    private Outcome issueGitHub(String clientId, Subject s, String name, Map<String, String> roles, Request req) {
        String target = GitHubLending.TARGET;
        String linkRefused = clientId + " is not allowed to use GitHub in " + s.tenant()
                + ". Ask a Zer0 admin to enable the agent link " + clientId + " → github.";
        AgentLinks.Link link = links.find(s.tenant(), clientId, target)
                .orElseThrow(() -> new Refusal("invalid_target", "no_link", linkRefused));
        if (!link.enabled()) {
            throw new Refusal("invalid_target", "link_disabled", linkRefused);
        }
        List<String> requested = AgentLinks.scopes(req.scope());
        for (String scope : requested) {
            if (!link.scopes().contains(scope) || !GitHubLending.SCOPES.contains(scope)) {
                throw new Refusal("invalid_scope", "scope_not_allowed",
                        "Scope " + scope + " is not allowed for " + clientId + " → " + target + ".");
            }
            if (GitHubLending.needsEditor(scope) && !Roles.atLeast(roles.get(clientId), "editor")) {
                throw new Refusal("invalid_scope", "needs_editor",
                        name + " can only read on GitHub: changes need the editor role on " + clientId + ".");
            }
        }
        if (!s.expiresAt().isAfter(tokens.clock().instant())) {
            throw new Refusal("invalid_grant", "subject_expired", "The subject token has expired.");
        }
        Connections.Connection c = connections.find(s.tenant(), Connections.GITHUB)
                .filter(x -> github.configured())
                .orElseThrow(() -> new Refusal("invalid_target", "not_connected", "GitHub is not connected for "
                        + s.tenant() + ". Ask a Zer0 admin to connect it at " + settings.issuer() + "/admin/t/"
                        + s.tenant() + "/connections."));
        GitHubApp.Token token;
        try {
            token = github.installationToken(Long.parseLong(c.externalId()), GitHubLending.permissions(requested));
        } catch (GitHubApp.GitHubException e) {
            throw new Refusal("temporarily_unavailable", "github_error", e.getMessage());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", token.value());
        body.put("issued_token_type", TYPE_ACCESS_TOKEN);
        body.put("token_type", "Bearer");
        body.put("expires_in", Math.max(1, Duration.between(tokens.clock().instant(), token.expiresAt()).toSeconds()));
        body.put("scope", String.join(" ", requested));
        body.put("github_account", c.accountLogin());
        return new Outcome(HttpStatus.OK, body);
    }

    /**
     * A Google access token from the person's own Google connection in the tenant (SMA-190), narrowed to the Google
     * scopes of the granted scopes. Rules on every exchange: the enabled link (client → google) allows every scope;
     * scopes that change something need the editor role on the calling agent; the person has connected Google in this
     * tenant and granted those scopes. Google sets the expiry (about an hour).
     */
    private Outcome issueGoogle(String clientId, Subject s, String name, Map<String, String> roles, Request req) {
        String target = GoogleLending.TARGET;
        String linkRefused = clientId + " is not allowed to use Google in " + s.tenant()
                + ". Ask a Zer0 admin to enable the agent link " + clientId + " → google.";
        AgentLinks.Link link = links.find(s.tenant(), clientId, target)
                .orElseThrow(() -> new Refusal("invalid_target", "no_link", linkRefused));
        if (!link.enabled()) {
            throw new Refusal("invalid_target", "link_disabled", linkRefused);
        }
        List<String> requested = AgentLinks.scopes(req.scope());
        for (String scope : requested) {
            if (!link.scopes().contains(scope) || !GoogleLending.SCOPES.contains(scope)) {
                throw new Refusal("invalid_scope", "scope_not_allowed",
                        "Scope " + scope + " is not allowed for " + clientId + " → " + target + ".");
            }
            if (GoogleLending.needsEditor(scope) && !Roles.atLeast(roles.get(clientId), "editor")) {
                throw new Refusal("invalid_scope", "needs_editor",
                        name + " can only read on Google: changes need the editor role on " + clientId + ".");
            }
        }
        if (!s.expiresAt().isAfter(tokens.clock().instant())) {
            throw new Refusal("invalid_grant", "subject_expired", "The subject token has expired.");
        }
        // Workspace access first (one admin approval, nobody else does anything); the person's own connection is the
        // fallback for people outside the tenant's Google domain or tenants without Workspace access.
        String domain = directory.tenant(s.tenant()).map(Directory.Tenant::googleDomain).orElse(null);
        if (workspace.covers(s.tenant(), domain, name)) {
            com.zer0.identity.GoogleSignIn.AccessToken token;
            try {
                token = workspace.lend(s.tenant(), name, GoogleLending.googleScopes(requested));
            } catch (com.zer0.connections.GoogleWorkspace.Refused e) {
                throw new Refusal("google_unreachable".equals(e.reason) ? "temporarily_unavailable" : "invalid_target",
                        e.reason, e.getMessage());
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("access_token", token.value());
            body.put("issued_token_type", TYPE_ACCESS_TOKEN);
            body.put("token_type", "Bearer");
            body.put("expires_in", Math.max(1, token.expiresIn()));
            body.put("scope", String.join(" ", requested));
            body.put("google_email", name);
            body.put("google_access", "workspace");
            return new Outcome(HttpStatus.OK, body);
        }
        if (!googleConnections.configured()) {
            throw new Refusal("invalid_target", "not_configured", "Google is not set up for " + s.tenant()
                    + ". Ask a Zer0 admin to turn on Google Workspace on the Connections page.");
        }
        com.zer0.identity.GoogleSignIn.AccessToken token;
        try {
            token = googleConnections.lend(s.tenant(), s.userId(), GoogleLending.googleScopes(requested),
                    settings.issuer() + "/me");
        } catch (GoogleConnections.LendRefused e) {
            throw new Refusal("google_error".equals(e.reason) ? "temporarily_unavailable" : "invalid_target",
                    e.reason, e.getMessage());
        }
        String email = googleConnections.find(s.tenant(), s.userId()).map(GoogleConnections.Connection::googleEmail)
                .orElse(null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", token.value());
        body.put("issued_token_type", TYPE_ACCESS_TOKEN);
        body.put("token_type", "Bearer");
        body.put("expires_in", Math.max(1, token.expiresIn()));
        body.put("scope", String.join(" ", requested));
        body.put("google_email", email);
        return new Outcome(HttpStatus.OK, body);
    }

    /**
     * The tenant's Figma token (C.6). Rules on every exchange: the enabled link (client → figma) allows every scope
     * (only figma:read exists; the viewer role on the calling agent, already checked, suffices); the tenant has
     * connected Figma and Figma still accepts the token. The answer is a one-hour lease: agents ask again after it.
     */
    private Outcome issueFigma(String clientId, Subject s, Request req) {
        String target = FigmaLending.TARGET;
        String linkRefused = clientId + " is not allowed to use Figma in " + s.tenant()
                + ". Ask a Zer0 admin to enable the agent link " + clientId + " → figma.";
        AgentLinks.Link link = links.find(s.tenant(), clientId, target)
                .orElseThrow(() -> new Refusal("invalid_target", "no_link", linkRefused));
        if (!link.enabled()) {
            throw new Refusal("invalid_target", "link_disabled", linkRefused);
        }
        List<String> requested = AgentLinks.scopes(req.scope());
        for (String scope : requested) {
            if (!link.scopes().contains(scope) || !FigmaLending.SCOPES.contains(scope)) {
                throw new Refusal("invalid_scope", "scope_not_allowed",
                        "Scope " + scope + " is not allowed for " + clientId + " → " + target + ".");
            }
        }
        if (!s.expiresAt().isAfter(tokens.clock().instant())) {
            throw new Refusal("invalid_grant", "subject_expired", "The subject token has expired.");
        }
        FigmaConnections.Lent lent;
        try {
            lent = figma.lend(s.tenant(), settings.issuer() + "/admin/t/" + s.tenant() + "/connections");
        } catch (FigmaConnections.LendRefused e) {
            throw new Refusal("figma_unreachable".equals(e.reason) ? "temporarily_unavailable" : "invalid_target",
                    e.reason, e.getMessage());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", lent.token());
        body.put("issued_token_type", TYPE_ACCESS_TOKEN);
        body.put("token_type", "Bearer");
        body.put("expires_in", FigmaLending.LEASE_SECONDS);
        body.put("scope", String.join(" ", requested));
        body.put("figma_account", lent.account());
        body.put("figma_header", FigmaLending.HEADER);
        return new Outcome(HttpStatus.OK, body);
    }

    /**
     * The tenant's LinkedIn page token (C.7). Rules on every exchange: the enabled link (client → linkedin) allows
     * every scope; linkedin:post needs the editor role on the calling agent; the tenant has connected LinkedIn, chosen
     * a page, and the token has not expired (it is refreshed first when due). expires_in is LinkedIn's time left, at
     * most a one-hour lease.
     */
    private Outcome issueLinkedIn(String clientId, Subject s, String name, Map<String, String> roles, Request req) {
        String target = LinkedInLending.TARGET;
        if (!linkedin.enabled()) {
            throw new Refusal("invalid_target", "linkedin_off", "LinkedIn page lending is switched off in this Zer0.");
        }
        String linkRefused = clientId + " is not allowed to use LinkedIn in " + s.tenant()
                + ". Ask a Zer0 admin to enable the agent link " + clientId + " → linkedin.";
        AgentLinks.Link link = links.find(s.tenant(), clientId, target)
                .orElseThrow(() -> new Refusal("invalid_target", "no_link", linkRefused));
        if (!link.enabled()) {
            throw new Refusal("invalid_target", "link_disabled", linkRefused);
        }
        List<String> requested = AgentLinks.scopes(req.scope());
        for (String scope : requested) {
            if (!link.scopes().contains(scope) || !LinkedInLending.SCOPES.contains(scope)) {
                throw new Refusal("invalid_scope", "scope_not_allowed",
                        "Scope " + scope + " is not allowed for " + clientId + " → " + target + ".");
            }
            if (LinkedInLending.needsEditor(scope) && !Roles.atLeast(roles.get(clientId), "editor")) {
                throw new Refusal("invalid_scope", "needs_editor",
                        name + " can only read on LinkedIn: posting needs the editor role on " + clientId + ".");
            }
        }
        if (!s.expiresAt().isAfter(tokens.clock().instant())) {
            throw new Refusal("invalid_grant", "subject_expired", "The subject token has expired.");
        }
        LinkedInConnections.Lent lent;
        try {
            lent = linkedin.lend(s.tenant(), settings.issuer() + "/admin/t/" + s.tenant() + "/connections");
        } catch (LinkedInConnections.LendRefused e) {
            throw new Refusal("linkedin_unreachable".equals(e.reason) ? "temporarily_unavailable" : "invalid_target",
                    e.reason, e.getMessage());
        }
        long left = Duration.between(linkedin.now(), lent.expiresAt()).toSeconds();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", lent.token());
        body.put("issued_token_type", TYPE_ACCESS_TOKEN);
        body.put("token_type", "Bearer");
        body.put("expires_in", Math.max(1, Math.min(LinkedInLending.LEASE_SECONDS, left)));
        body.put("scope", String.join(" ", requested));
        body.put("organization_urn", lent.organizationUrn());
        body.put("organization_name", lent.organizationName());
        return new Outcome(HttpStatus.OK, body);
    }

    private static String display(AppUser person) {
        return person.email() != null ? person.email() : person.id();
    }

    private static String string(JWTClaimsSet c, String name) {
        try {
            return c.getStringClaim(name);
        } catch (ParseException e) {
            return null;
        }
    }

    private static void logLine(String clientId, String[] who, Request req, String decision, String reason) {
        log.info("token_exchange client={} sub={} tenant={} audience={} scope={} decision={} reason={}", clientId,
                who[0], who[1], req.audience(), req.scope() == null ? null : req.scope().replace(' ', ','), decision,
                reason);
    }

    /** An RFC 6749 error body (400). */
    public static Outcome error(String error, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        body.put("error_description", description);
        return new Outcome(HttpStatus.BAD_REQUEST, body);
    }
}
