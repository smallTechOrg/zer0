package com.zer0.web;

import com.zer0.identity.Directory;
import com.zer0.identity.OidcClients;
import com.zer0.identity.Roles;
import com.zer0.identity.WebSessions;
import com.zer0.mcp.AgentRegistry;
import com.zer0.slack.SlackMembers;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin pages for tenant owners and admins: members, invites, tenant roles, the per-agent role grid, domain
 * auto-join with default roles; and, for owners of the default tenant, the agents' OIDC clients. Every POST needs
 * the session's CSRF token; every change is logged by id (never a secret).
 */
@RestController
public class AdminPagesController {

    private static final Logger log = LoggerFactory.getLogger(AdminPagesController.class);
    private static final Map<String, String> MESSAGES = Map.ofEntries(
            Map.entry("saved", "Saved."),
            Map.entry("invited", "Invitation saved. The person accepts it on My access after signing in."),
            Map.entry("removed", "Removed."),
            Map.entry("preassigned", "Saved. These roles apply when the person joins (domain auto-join at their first "
                    + "Google sign-in, or an accepted invite)."),
            Map.entry("last-owner", "An organisation needs at least one owner."),
            Map.entry("owners-only", "Only an owner can change owners."),
            Map.entry("not-allowed", "You are not an admin here any more."),
            Map.entry("operators-only", "Only a Zer0 operator can set the auto-join domain."),
            Map.entry("bad-email", "That is not an email address."),
            Map.entry("bad-input", "Some values were not valid and were skipped."),
            Map.entry("exists", "A client with that name already exists."),
            Map.entry("env-managed", "This client comes from the agent registry (agents.json) or the environment "
                    + "(ZER0_OIDC_CLIENTS / ZER0_OIDC_SECRET_*)."));

    private final WebAuth auth;
    private final Directory directory;
    private final OidcClients clients;
    private final AgentRegistry agents;
    private final SlackMembers slackMembers;
    private final String issuer;

    private final com.zer0.agents.Agents registry;
    private final com.zer0.claude.ClaudeAccess claude;
    private final java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
            .version(java.net.http.HttpClient.Version.HTTP_1_1).connectTimeout(java.time.Duration.ofSeconds(5))
            .followRedirects(java.net.http.HttpClient.Redirect.NEVER).build();

    public AdminPagesController(WebAuth auth, Directory directory, OidcClients clients, AgentRegistry agents,
            SlackMembers slackMembers, com.zer0.config.Zer0Properties props, com.zer0.agents.Agents registry,
            com.zer0.claude.ClaudeAccess claude) {
        this.claude = claude;
        this.registry = registry;
        this.issuer = props.identity().issuer();
        this.slackMembers = slackMembers;
        this.auth = auth;
        this.directory = directory;
        this.clients = clients;
        this.agents = agents;
    }

    // ---- access checks ----

    private sealed interface Gate permits Allowed, Refused {}

    private record Allowed(WebSessions.Session session) implements Gate {}

    private record Refused(ResponseEntity<String> response) implements Gate {}

    /** GET: sign in first, then owner/admin of the tenant (or operator when tenant is null). */
    private Gate gateGet(HttpServletRequest request, String tenant) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return new Refused(Html.redirect(WebAuth.loginFor(request)));
        }
        return check(session.get(), tenant);
    }

    /** POST: a session, its CSRF token, and owner/admin of the tenant (or operator). Never a redirect to sign in. */
    private Gate gatePost(HttpServletRequest request, String tenant, String csrf) {
        var session = auth.session(request);
        if (session.isEmpty() || !WebSessions.csrfValid(session.get(), csrf)) {
            return new Refused(Html.page(HttpStatus.FORBIDDEN, "Not allowed",
                    "<p class=\"err\">Your session or this form has expired. Go back, reload and try again.</p>"));
        }
        return check(session.get(), tenant);
    }

    private Gate check(WebSessions.Session session, String tenant) {
        boolean ok = tenant == null ? auth.operator(session)
                : Roles.validSlug(tenant) && auth.managesTenant(session, tenant);
        if (!ok) {
            return new Refused(Html.page(HttpStatus.FORBIDDEN, "Not allowed",
                    "<p>You are not an admin here.</p>", Html.nav(auth.managesAny(session))));
        }
        return new Allowed(session);
    }

    private static String message(String key) {
        String text = key == null ? null : MESSAGES.get(key);
        return text == null ? "" : "<p class=\"note\"><b>" + Html.e(text) + "</b></p>";
    }

    // ---- index ----

    @GetMapping("/admin")
    public ResponseEntity<String> index(HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return Html.redirect(WebAuth.loginFor(request));
        }
        var managed = directory.memberships(session.get().user().id()).stream()
                .filter(m -> Roles.manages(m.tenantRole())).toList();
        boolean operator = auth.operator(session.get());
        if (managed.isEmpty() && !operator) {
            return Html.page(HttpStatus.FORBIDDEN, "Not allowed", "<p>You are not an admin of any organisation.</p>",
                    Html.nav(false));
        }
        StringBuilder body = new StringBuilder("<h2>Organisations</h2><ul>");
        for (var m : managed) {
            body.append("<li><a href=\"/admin/t/").append(Html.e(m.tenant())).append("\">").append(Html.e(m.tenantName()))
                    .append("</a> <span class=\"note\">(").append(Html.e(m.tenantRole())).append(")</span></li>");
        }
        body.append("</ul>");
        if (operator) {
            body.append("<h2>Zer0</h2><ul><li><a href=\"/admin/agents\">Agents</a></li>")
                    .append("<li><a href=\"/admin/models\">Models</a> <span class=\"note\">(which Claude model Zer0 uses)</span></li>")
                    .append("<li><a href=\"/admin/clients\">Agents' sign-in (OIDC clients)</a></li>")
                    .append("<li><a href=\"/admin/turns?limit=50\">Recent turns (JSON)</a></li>")
                    .append("<li><a href=\"/admin/feedback/summary\">Ratings summary (JSON)</a></li></ul>");
        }
        return Html.page(HttpStatus.OK, "Admin", body.toString(), Html.nav(true));
    }

    // ---- one tenant ----

    /** The agents an admin can give roles for: the registry, configured MCP agents, OIDC clients and any in use. */
    private List<String> agentNames(String tenant) {
        TreeSet<String> names = new TreeSet<>(agents.servers());
        names.addAll(registry.names());
        clients.all().forEach(c -> names.add(c.clientId()));
        names.addAll(directory.agentsInUse(tenant));
        return List.copyOf(names);
    }

    @GetMapping("/admin/t/{tenant}")
    public ResponseEntity<String> tenant(@PathVariable String tenant, @RequestParam(name = "msg", required = false) String msg,
            HttpServletRequest request) {
        Gate gate = gateGet(request, tenant);
        if (gate instanceof Refused r) {
            return r.response();
        }
        WebSessions.Session session = ((Allowed) gate).session();
        Directory.Tenant t = directory.tenant(tenant).orElseThrow();
        boolean owner = auth.ownsTenant(session, tenant);
        List<Directory.Member> members = directory.members(tenant);
        List<String> agentList = agentNames(tenant);
        String base = "/admin/t/" + Html.e(tenant);
        StringBuilder b = new StringBuilder(message(msg));

        b.append("<h2>Members</h2><table><tr><th>Person</th><th>Signed in</th><th>Organisation role</th><th></th></tr>");
        for (Directory.Member m : members) {
            boolean editable = owner || !"owner".equals(m.tenantRole());
            b.append("<tr><td>").append(Html.e(m.user().email()))
                    .append(m.user().name() == null ? "" : "<br><span class=\"note\">" + Html.e(m.user().name()) + "</span>")
                    .append("</td><td>").append(m.user().signedIn() ? "yes" : "not yet").append("</td><td>");
            if (editable) {
                b.append("<form class=\"inline\" method=\"post\" action=\"").append(base).append("/members/role\">")
                        .append(Html.csrf(session)).append("<input type=\"hidden\" name=\"user\" value=\"")
                        .append(Html.e(m.user().id())).append("\">")
                        .append(select("tenant_role", owner ? Roles.TENANT_ROLES : List.of("member", "admin"),
                                m.tenantRole(), false))
                        .append(" <button>Change</button></form>");
            } else {
                b.append(Html.e(m.tenantRole()));
            }
            b.append("</td><td>");
            if (editable) {
                b.append("<form class=\"inline\" method=\"post\" action=\"").append(base).append("/members/remove\">")
                        .append(Html.csrf(session)).append("<input type=\"hidden\" name=\"user\" value=\"")
                        .append(Html.e(m.user().id())).append("\"><button>Remove</button></form>");
            }
            b.append("</td></tr>");
        }
        b.append("</table>");

        b.append("<h2>Invite</h2><form method=\"post\" action=\"").append(base).append("/invites\">")
                .append(Html.csrf(session))
                .append("<input type=\"email\" name=\"email\" required placeholder=\"name@example.com\" size=\"32\"> ")
                .append(select("tenant_role", owner ? Roles.TENANT_ROLES : List.of("member", "admin"), "member", false))
                .append(" <button>Invite</button></form><p class=\"note\">The person joins when they accept it on "
                        + "My access (after signing in with Google), with the default agent roles below.</p>");
        var invites = directory.invites(tenant);
        if (!invites.isEmpty()) {
            b.append("<table><tr><th>Pending invite</th><th>Role</th><th>By</th><th></th></tr>");
            for (Directory.Invite i : invites) {
                b.append("<tr><td>").append(Html.e(i.email())).append("</td><td>").append(Html.e(i.tenantRole()))
                        .append("</td><td>").append(Html.e(i.invitedBy() == null ? "-" : i.invitedBy()))
                        .append("</td><td><form class=\"inline\" method=\"post\" action=\"").append(base)
                        .append("/invites/cancel\">").append(Html.csrf(session))
                        .append("<input type=\"hidden\" name=\"email\" value=\"").append(Html.e(i.email()))
                        .append("\"><button>Cancel</button></form></td></tr>");
            }
            b.append("</table>");
        }

        b.append("<h2>Agent roles</h2>");
        if (members.isEmpty() || agentList.isEmpty()) {
            b.append("<p>No members or no agents yet.</p>");
        } else {
            b.append("<form method=\"post\" action=\"").append(base).append("/roles\">").append(Html.csrf(session))
                    .append("<table><tr><th>Person</th>");
            agentList.forEach(a -> b.append("<th>").append(Html.e(a)).append("</th>"));
            b.append("</tr>");
            for (Directory.Member m : members) {
                b.append("<tr><td>").append(Html.e(m.user().email())).append("</td>");
                for (String a : agentList) {
                    b.append("<td>").append(select("role." + m.user().id() + "." + a, Roles.AGENT_ROLES,
                            m.roles().get(a), true)).append("</td>");
                }
                b.append("</tr>");
            }
            b.append("</table><button>Save roles</button></form>");
        }

        b.append("<h2>Roles before someone joins</h2><p class=\"note\">Agent roles for an email that is not a "
                + "member yet. They replace the default roles when the person joins (auto-join at their first Google "
                + "sign-in, or an accepted invite) and give no access before that. For someone who is already a "
                + "member, this sets their roles directly.</p>");
        if (!agentList.isEmpty()) {
            b.append("<form method=\"post\" action=\"").append(base).append("/preassign\">").append(Html.csrf(session))
                    .append("<table><tr><th>Email</th>");
            agentList.forEach(a -> b.append("<th>").append(Html.e(a)).append("</th>"));
            b.append("</tr><tr><td><input type=\"email\" name=\"email\" required placeholder=\"name@example.com\" "
                    + "size=\"28\"></td>");
            for (String a : agentList) {
                b.append("<td>").append(select("pre." + a, Roles.AGENT_ROLES, null, true)).append("</td>");
            }
            b.append("</tr></table><button>Save</button></form>");
            var pending = directory.preassigned(tenant);
            if (!pending.isEmpty()) {
                b.append("<table><tr><th>Waiting for</th>");
                agentList.forEach(a -> b.append("<th>").append(Html.e(a)).append("</th>"));
                b.append("<th>By</th><th></th></tr>");
                for (Directory.Preassigned p : pending) {
                    b.append("<tr><td>").append(Html.e(p.email())).append("</td>");
                    for (String a : agentList) {
                        b.append("<td>").append(Html.e(p.roles().getOrDefault(a, "none"))).append("</td>");
                    }
                    b.append("<td>").append(Html.e(p.assignedBy() == null ? "-" : p.assignedBy()))
                            .append("</td><td><form class=\"inline\" method=\"post\" action=\"").append(base)
                            .append("/preassign/cancel\">").append(Html.csrf(session))
                            .append("<input type=\"hidden\" name=\"email\" value=\"").append(Html.e(p.email()))
                            .append("\"><button>Cancel</button></form></td></tr>");
                }
                b.append("</table>");
            }
        }

        b.append("<h2>Agent links</h2><p><a href=\"").append(base).append("/agent-links\">Agent links</a> "
                + "<span class=\"note\">Which agent may act for a person with another agent, and with which scopes "
                + "(e.g. account0 → inbox0, read invoices).</span></p>");
        b.append("<h2>Connections</h2><p><a href=\"").append(base).append("/connections\">Connections</a> "
                + "<span class=\"note\">Accounts Zer0 holds for the team and lends to agents (GitHub).</span></p>");
        b.append("<h2>Slack channels</h2><p><a href=\"").append(base).append("/channels\">Channels</a> "
                + "<span class=\"note\">Switch Zer0 On, Quiet or Off per Slack channel.</span></p>");
        boolean claudeOn = claude.enabled(tenant);
        b.append("<h2>Claude</h2><form method=\"post\" action=\"").append(base).append("/claude\">")
                .append(Html.csrf(session)).append("<p>Using Zer0 from Claude is <b>").append(claudeOn ? "on" : "off")
                .append("</b>. <input type=\"hidden\" name=\"enabled\" value=\"").append(!claudeOn)
                .append("\"><button>").append(claudeOn ? "Turn off" : "Turn on").append("</button></p></form>")
                .append("<p class=\"note\">When on, members add the connector <code>").append(Html.e(issuer))
                .append("/mcp</code> in Claude (claude.ai, Desktop or Claude Code), sign in, and use the agents' "
                        + "tools they have roles for. Turning it off stops every Claude connection in this "
                        + "organisation at once.</p>");

        b.append("<h2>Auto-join and default roles</h2><form method=\"post\" action=\"").append(base)
                .append("/settings\">").append(Html.csrf(session))
                .append("<p>Google domain <input name=\"google_domain\" value=\"").append(Html.e(t.googleDomain()))
                .append("\" placeholder=\"example.com\"").append(auth.operator(session) ? "" : " readonly")
                .append("> <span class=\"note\">Set by Zer0 operators. Google Workspace accounts of this "
                        + "domain join as members at first sign-in; empty = nobody joins by themselves.</span></p>"
                        + "<table><tr><th>Agent</th><th>Default role for new members</th></tr>");
        Map<String, String> defaults = directory.defaultRoles(tenant);
        for (String a : agentList) {
            b.append("<tr><td>").append(Html.e(a)).append("</td><td>")
                    .append(select("default." + a, Roles.AGENT_ROLES, defaults.get(a), true)).append("</td></tr>");
        }
        b.append("</table><button>Save</button></form>");

        if (owner) {
            b.append("<h2>Slack</h2><form method=\"post\" action=\"").append(base).append("/slack/link-members\">")
                    .append(Html.csrf(session))
                    .append("<button>Link all Slack workspace members</button></form><p class=\"note\">Owners only. "
                            + "Links every member of Zer0's Slack workspace whose Slack email is in the domain above "
                            + "to the Zer0 account with that email, so Zer0's agents work for them in Slack right "
                            + "away. People who are not members yet join with the default roles; members keep "
                            + "their roles. Skips bots, guests, Slack Connect users, deactivated accounts, emails "
                            + "outside the domain and people an admin removed. Run it again when people join.</p>");
        }
        return Html.page(HttpStatus.OK, t.name() + " · Admin", b.toString(), Html.nav(true));
    }

    private static String select(String name, List<String> options, String selected, boolean allowNone) {
        StringBuilder s = new StringBuilder("<select name=\"").append(Html.e(name)).append("\">");
        if (allowNone) {
            s.append("<option value=\"\"").append(selected == null ? " selected" : "").append(">none</option>");
        }
        for (String o : options) {
            s.append("<option value=\"").append(Html.e(o)).append("\"").append(o.equals(selected) ? " selected" : "")
                    .append(">").append(Html.e(o)).append("</option>");
        }
        return s.append("</select>").toString();
    }

    private static ResponseEntity<String> back(String tenant, String msg) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .location(java.net.URI.create("/admin/t/" + tenant + "?msg=" + msg)).body("");
    }

    @PostMapping("/admin/t/{tenant}/members/role")
    public ResponseEntity<String> setTenantRole(@PathVariable String tenant, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, tenant, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        WebSessions.Session session = ((Allowed) gate).session();
        String user = form.get("user");
        String role = form.get("tenant_role");
        if (user == null || !Roles.validTenantRole(role)) {
            return back(tenant, "bad-input");
        }
        // Checked and applied in one transaction with the tenant locked: two owners demoting each other at once
        // cannot leave the tenant without an owner.
        Directory.Change result = directory.changeMembership(tenant, session.user().id(), user, role);
        if (result == Directory.Change.DONE) {
            log.info("Admin {} set tenant role of {} in {} to {}", session.user().id(), user, tenant, role);
        }
        return back(tenant, message(result, "saved"));
    }

    @PostMapping("/admin/t/{tenant}/members/remove")
    public ResponseEntity<String> removeMember(@PathVariable String tenant, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, tenant, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        WebSessions.Session session = ((Allowed) gate).session();
        String user = form.get("user");
        if (user == null) {
            return back(tenant, "bad-input");
        }
        Directory.Change result = directory.changeMembership(tenant, session.user().id(), user, null);
        if (result == Directory.Change.DONE) {
            log.info("Admin {} removed {} from {}", session.user().id(), user, tenant);
        }
        return back(tenant, message(result, "removed"));
    }

    /** Owners only: links every eligible member of the tenant's Slack workspace (see {@link SlackMembers}). */
    @PostMapping("/admin/t/{tenant}/slack/link-members")
    public ResponseEntity<String> linkSlackMembers(@PathVariable String tenant, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, tenant, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        WebSessions.Session session = ((Allowed) gate).session();
        if (!auth.ownsTenant(session, tenant)) {
            return Html.page(HttpStatus.FORBIDDEN, "Not allowed", "<p>Only an owner can link the Slack workspace's "
                    + "members.</p>", Html.nav(true));
        }
        SlackMembers.Report report;
        try {
            report = slackMembers.linkAll(tenant);
        } catch (SlackMembers.NotPossible e) {
            return Html.page(HttpStatus.CONFLICT, "Slack members", "<p class=\"err\">" + Html.e(e.getMessage())
                    + "</p><p><a href=\"/admin/t/" + Html.e(tenant) + "\">Back</a></p>", Html.nav(true));
        }
        log.info("Owner {} linked the Slack members of {} to {}: {}", session.user().id(), report.teamId(), tenant,
                report.counts());
        StringBuilder b = new StringBuilder("<p>Workspace <code>").append(Html.e(report.teamId())).append("</code>: ");
        b.append(String.join(", ", report.counts().entrySet().stream()
                .map(e -> e.getValue() + " " + Html.e(e.getKey().text())).toList()));
        b.append(".</p><table><tr><th>Slack user</th><th>Email</th><th>Result</th></tr>");
        for (SlackMembers.Outcome o : report.outcomes()) {
            if (o.result() == SlackMembers.Result.BOT) {
                continue;
            }
            b.append("<tr><td>").append(Html.e(o.name())).append(" <span class=\"note\">")
                    .append(Html.e(o.slackUserId())).append("</span></td><td>")
                    .append(Html.e(o.email() == null ? "-" : o.email())).append("</td><td>")
                    .append(Html.e(o.result().text())).append("</td></tr>");
        }
        b.append("</table><p><a href=\"/admin/t/").append(Html.e(tenant)).append("\">Back</a></p>");
        return Html.page(HttpStatus.OK, "Slack members", b.toString(), Html.nav(true));
    }

    private static String message(Directory.Change result, String done) {
        return switch (result) {
            case DONE -> done;
            case NOT_MEMBER -> "bad-input";
            case OWNERS_ONLY -> "owners-only";
            case LAST_OWNER -> "last-owner";
            case NOT_ALLOWED -> "not-allowed";
        };

    }

    @PostMapping("/admin/t/{tenant}/invites")
    public ResponseEntity<String> invite(@PathVariable String tenant, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, tenant, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        WebSessions.Session session = ((Allowed) gate).session();
        String email = Roles.lower(form.get("email"));
        String role = form.getOrDefault("tenant_role", "member");
        if (email == null || !email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || email.length() > 254) {
            return back(tenant, "bad-email");
        }
        if (!Roles.validTenantRole(role)) {
            return back(tenant, "bad-input");
        }
        if ("owner".equals(role) && !auth.ownsTenant(session, tenant)) {
            return back(tenant, "owners-only");
        }
        // Always a pending invite, and the same answer whether or not Zer0 knows the email: nobody is added to a
        // tenant without accepting, and the form tells nothing about who has an account.
        directory.invite(tenant, email, role, session.user().id());
        log.info("Admin {} invited a person to {} as {}", session.user().id(), tenant, role);
        return back(tenant, "invited");
    }

    @PostMapping("/admin/t/{tenant}/invites/cancel")
    public ResponseEntity<String> cancelInvite(@PathVariable String tenant, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, tenant, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        if (form.get("email") != null) {
            directory.cancelInvite(tenant, form.get("email"));
        }
        return back(tenant, "removed");
    }

    /**
     * Roles for an email before the person joins: fields {@code email} and {@code pre.<agent>} = viewer | editor |
     * admin | "" (none). For an email that already belongs to a member, the roles are set on the member directly.
     */
    @PostMapping("/admin/t/{tenant}/preassign")
    public ResponseEntity<String> preassign(@PathVariable String tenant, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, tenant, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        WebSessions.Session session = ((Allowed) gate).session();
        String email = Roles.lower(form.get("email"));
        if (email == null || !email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || email.length() > 254) {
            return back(tenant, "bad-email");
        }
        Map<String, String> roles = new LinkedHashMap<>();
        for (var e : form.entrySet()) {
            if (!e.getKey().startsWith("pre.") || e.getValue() == null || e.getValue().isBlank()) {
                continue;
            }
            String agent = e.getKey().substring(4);
            if (!Roles.validAgentName(agent) || !Roles.validAgentRole(e.getValue())) {
                return back(tenant, "bad-input");
            }
            roles.put(agent, e.getValue());
        }
        var known = directory.userByEmail(email).filter(u -> directory.tenantRole(tenant, u.id()).isPresent());
        if (known.isPresent()) {
            String user = known.get().id();
            for (String agent : agentNames(tenant)) {
                directory.setAgentRole(tenant, user, agent, roles.get(agent));
            }
            log.info("Admin {} set the roles of member {} in {} to {}", session.user().id(), user, tenant, roles);
            return back(tenant, "saved");
        }
        directory.preassign(tenant, email, roles, session.user().id());
        log.info("Admin {} pre-assigned roles in {} for a person who has not joined: {}", session.user().id(), tenant,
                roles);
        return back(tenant, "preassigned");
    }

    @PostMapping("/admin/t/{tenant}/preassign/cancel")
    public ResponseEntity<String> cancelPreassign(@PathVariable String tenant, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, tenant, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        if (form.get("email") != null) {
            directory.preassign(tenant, form.get("email"), Map.of(), null);
        }
        return back(tenant, "removed");
    }

    /** The grid: fields {@code role.<user id>.<agent>} = viewer | editor | admin | "" (none). */
    @PostMapping("/admin/t/{tenant}/roles")
    public ResponseEntity<String> roles(@PathVariable String tenant, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, tenant, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        WebSessions.Session session = ((Allowed) gate).session();
        boolean skipped = false;
        for (var e : form.entrySet()) {
            if (!e.getKey().startsWith("role.")) {
                continue;
            }
            String rest = e.getKey().substring(5);
            int dot = rest.lastIndexOf('.');
            String user = dot > 0 ? rest.substring(0, dot) : null;
            String agent = dot > 0 ? rest.substring(dot + 1) : null;
            String role = e.getValue() == null || e.getValue().isBlank() ? null : e.getValue();
            if (user == null || !Roles.validAgentName(agent) || (role != null && !Roles.validAgentRole(role))
                    || directory.tenantRole(tenant, user).isEmpty()) {
                skipped = true;
                continue;
            }
            String before = directory.agentRoles(tenant, user).get(agent);
            if (!java.util.Objects.equals(before, role)) {
                directory.setAgentRole(tenant, user, agent, role);
                log.info("Admin {} set role of {} for {} in {} to {}", session.user().id(), user, agent, tenant,
                        role == null ? "none" : role);
            }
        }
        return back(tenant, skipped ? "bad-input" : "saved");
    }

    /** SMA-225: allow or stop using Zer0 from Claude in this tenant. */
    @PostMapping("/admin/t/{tenant}/claude")
    public ResponseEntity<String> claude(@PathVariable String tenant, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, tenant, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        boolean enabled = "true".equals(form.get("enabled"));
        claude.setEnabled(tenant, enabled);
        log.info("Admin {} turned Claude {} for {}", ((Allowed) gate).session().user().id(), enabled ? "on" : "off",
                tenant);
        return back(tenant, "saved");
    }

    @PostMapping("/admin/t/{tenant}/settings")
    public ResponseEntity<String> settings(@PathVariable String tenant, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, tenant, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        WebSessions.Session session = ((Allowed) gate).session();
        String domain = Roles.lower(form.get("google_domain"));
        String current = directory.tenant(tenant).map(Directory.Tenant::googleDomain).orElse(null);
        boolean changesDomain = domain != null && !domain.equals(current == null ? "" : current);
        boolean bad = false;
        String refused = null;
        if (changesDomain && !auth.operator(session)) {
            // The auto-join domain decides who joins a tenant: only operators may set it, so no tenant admin can
            // claim another organisation's people.
            refused = "operators-only";
        } else if (changesDomain && !domain.isEmpty()
                && !domain.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")) {
            bad = true;
        } else if (changesDomain) {
            directory.setDomain(tenant, domain);
        }
        Map<String, String> defaults = new LinkedHashMap<>();
        for (var e : form.entrySet()) {
            if (e.getKey().startsWith("default.") && e.getValue() != null && !e.getValue().isBlank()) {
                String agent = e.getKey().substring(8);
                if (Roles.validAgentName(agent) && Roles.validAgentRole(e.getValue())) {
                    defaults.put(agent, e.getValue());
                } else {
                    bad = true;
                }
            }
        }
        directory.setDefaultRoles(tenant, defaults);
        log.info("Admin {} changed auto-join settings of {}: domain={} defaults={}", session.user().id(), tenant,
                domain, defaults);
        return back(tenant, refused != null ? refused : bad ? "bad-input" : "saved");
    }

    // ---- the agent registry (operators) ----

    /** One registry agent as the page shows it: its health answer is fetched live. */
    private record AgentRow(com.zer0.agents.Agents.Agent agent, String health) {}

    @GetMapping("/admin/agents")
    public ResponseEntity<String> agentsPage(HttpServletRequest request) {
        Gate gate = gateGet(request, null);
        if (gate instanceof Refused r) {
            return r.response();
        }
        List<java.util.concurrent.CompletableFuture<AgentRow>> rows = registry.all().stream()
                .map(a -> java.util.concurrent.CompletableFuture.supplyAsync(() -> new AgentRow(a, health(a))))
                .toList();
        java.util.Set<String> called = new java.util.HashSet<>(agents.servers());
        java.util.Set<String> signIn = new java.util.HashSet<>();
        clients.all().forEach(c -> signIn.add(c.clientId()));
        StringBuilder b = new StringBuilder("<p class=\"note\">Zer0's one list of agents: <code>agents.json</code> in "
                + "the zer0 repo (spec/agent-standard.md). Zer0 calls an agent over MCP when its token "
                + "(<code>zer0-mcp-token-&lt;name&gt;</code>) has a value.</p>");
        b.append("<table><tr><th>Agent</th><th>MCP</th><th>Sign-in</th><th>Health</th></tr>");
        for (var f : rows) {
            AgentRow row = f.join();
            var a = row.agent();
            b.append("<tr><td><a href=\"").append(Html.e(a.url())).append("\">").append(Html.e(a.name()))
                    .append("</a><br><span class=\"note\">").append(Html.e(a.title())).append("</span></td><td>")
                    .append(!a.hasMcp() ? "none yet" : called.contains(a.name()) ? "called" : "off: no token")
                    .append("</td><td>").append(signIn.contains(a.name()) ? "OIDC client" : "not registered")
                    .append("</td><td>").append(Html.e(row.health())).append("</td></tr>");
        }
        b.append("</table>");
        return Html.page(HttpStatus.OK, "Agents", b.toString(), Html.nav(true));
    }

    /** "ok · 3f2c1a9", "error · …", or why the agent's /health did not answer. Never follows redirects. */
    private String health(com.zer0.agents.Agents.Agent a) {
        try {
            var response = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(a.healthUrl()))
                    .timeout(java.time.Duration.ofSeconds(15)).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            String body = response.body() == null ? "" : response.body();
            try {
                var json = com.google.gson.JsonParser.parseString(body).getAsJsonObject();
                String status = json.has("status") ? json.get("status").getAsString() : "no status";
                String version = json.has("version") ? json.get("version").getAsString() : "no version";
                return status + " · " + version + (response.statusCode() == 200 ? "" : " (HTTP " + response.statusCode() + ")");
            } catch (RuntimeException notJson) {
                return "HTTP " + response.statusCode() + ", not the standard health answer";
            }
        } catch (Exception e) {
            return "no answer: " + e.getClass().getSimpleName();
        }
    }

    // ---- OIDC clients (operators) ----

    @GetMapping("/admin/clients")
    public ResponseEntity<String> clientsPage(@RequestParam(name = "msg", required = false) String msg,
            HttpServletRequest request) {
        Gate gate = gateGet(request, null);
        if (gate instanceof Refused r) {
            return r.response();
        }
        return clientsPage(((Allowed) gate).session(), message(msg), null);
    }

    private ResponseEntity<String> clientsPage(WebSessions.Session session, String note, String shownSecret) {
        StringBuilder b = new StringBuilder(note);
        if (shownSecret != null) {
            b.append(shownSecret);
        }
        b.append("<p class=\"note\">Each agent signs people in through Zer0 as an OIDC client (client_id = agent "
                + "name). Discovery: <code>").append(Html.e(issuer))
                .append("/.well-known/openid-configuration</code>.</p>");
        b.append("<table><tr><th>Client</th><th>Redirect URIs (exact)</th><th>Secret</th><th></th></tr>");
        for (OidcClients.Client c : clients.all()) {
            b.append("<tr><td>").append(Html.e(c.clientId())).append(c.fromEnv() ? "<br><span class=\"note\">from "
                    + "the agent registry</span>" : "").append("</td><td>");
            if (c.fromEnv()) {
                c.redirectUris().forEach(u -> b.append(Html.e(u)).append("<br>"));
            } else {
                b.append("<form method=\"post\" action=\"/admin/clients/").append(Html.e(c.clientId()))
                        .append("/uris\">").append(Html.csrf(session)).append("<textarea name=\"redirect_uris\" rows=\"3\" cols=\"50\">")
                        .append(Html.e(String.join("\n", c.redirectUris()))).append("</textarea><br><button>Save URIs</button></form>");
            }
            b.append("</td><td>").append(!c.hasSecret() ? "not set" : c.secretFromEnv() ? "from ZER0_OIDC_SECRET_*"
                    : "set" + (c.secretSetAt() == null ? "" : " " + Html.e(c.secretSetAt().toLocalDate().toString())))
                    .append("</td><td>");
            if (!c.secretFromEnv()) {
                b.append("<form class=\"inline\" method=\"post\" action=\"/admin/clients/").append(Html.e(c.clientId()))
                        .append("/rotate\">").append(Html.csrf(session)).append("<button>")
                        .append(c.hasSecret() ? "Rotate secret" : "Create secret").append("</button></form>");
            }
            b.append("</td></tr>");
        }
        b.append("</table><h2>Add a client</h2><form method=\"post\" action=\"/admin/clients\">").append(Html.csrf(session))
                .append("<p>Agent name <input name=\"client_id\" required pattern=\"[a-z0-9][a-z0-9_-]{0,30}\"></p>")
                .append("<p>Redirect URIs, one per line<br><textarea name=\"redirect_uris\" rows=\"3\" cols=\"50\" "
                        + "required></textarea></p><button>Add</button></form>");
        return Html.page(HttpStatus.OK, "Agents' sign-in", b.toString(), Html.nav(true));
    }

    private static List<String> uris(String text) {
        return text == null ? List.of() : Arrays.stream(text.split("[\\s]+")).filter(s -> !s.isBlank()).map(String::strip)
                .distinct().toList();
    }

    @PostMapping("/admin/clients")
    public ResponseEntity<String> createClient(@RequestParam Map<String, String> form, HttpServletRequest request) {
        Gate gate = gatePost(request, null, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        String id = Roles.lower(form.get("client_id"));
        List<String> uris = uris(form.get("redirect_uris"));
        if (!Roles.validAgentName(id) || uris.isEmpty() || !uris.stream().allMatch(OidcClients::validRedirectUri)) {
            return clientsBack("bad-input");
        }
        if (clients.find(id).isPresent()) {
            return clientsBack("exists");
        }
        clients.create(id, uris);
        log.info("Admin {} added OIDC client {}", ((Allowed) gate).session().user().id(), id);
        return clientsBack("saved");
    }

    @PostMapping("/admin/clients/{client}/uris")
    public ResponseEntity<String> clientUris(@PathVariable String client, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, null, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        List<String> uris = uris(form.get("redirect_uris"));
        if (uris.isEmpty() || !uris.stream().allMatch(OidcClients::validRedirectUri)) {
            return clientsBack("bad-input");
        }
        if (!clients.setRedirectUris(client, uris)) {
            return clientsBack("env-managed");
        }
        log.info("Admin {} changed redirect URIs of {}", ((Allowed) gate).session().user().id(), client);
        return clientsBack("saved");
    }

    /** A new secret, shown once on this response and never again. */
    @PostMapping("/admin/clients/{client}/rotate")
    public ResponseEntity<String> rotate(@PathVariable String client, @RequestParam Map<String, String> form,
            HttpServletRequest request) {
        Gate gate = gatePost(request, null, form.get(WebSessions.CSRF_FIELD));
        if (gate instanceof Refused r) {
            return r.response();
        }
        WebSessions.Session session = ((Allowed) gate).session();
        Optional<String> secret = clients.find(client).flatMap(c -> clients.rotate(c.clientId()));
        if (secret.isEmpty()) {
            return clientsBack("env-managed");
        }
        log.info("Admin {} rotated the secret of {}", session.user().id(), client);
        String shown = "<p><b>New secret for " + Html.e(client) + "</b> (shown once; set it as <code>"
                + Html.e(client.toUpperCase(java.util.Locale.ROOT).replace('-', '_')) + "_ZER0_CLIENT_SECRET</code> on "
                + "the agent; the old one stops working now):</p><p class=\"secret\">" + Html.e(secret.get()) + "</p>";
        return clientsPage(session, "", shown);
    }

    private static ResponseEntity<String> clientsBack(String msg) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(java.net.URI.create("/admin/clients?msg=" + msg))
                .body("");
    }
}
