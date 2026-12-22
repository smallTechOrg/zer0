package com.zer0.web;

import com.zer0.identity.Directory;
import com.zer0.identity.Roles;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** "My access": any signed-in person's tenants, roles and linked Slack accounts. */
@RestController
public class MeController {

    private final WebAuth auth;
    private final Directory directory;
    private final com.zer0.claude.ClaudeAccess claude;
    private final com.zer0.connections.GoogleConnections google;
    private final GoogleConnectController googleConnect;
    private final com.zer0.connections.GoogleWorkspace workspace;

    public MeController(WebAuth auth, Directory directory, com.zer0.claude.ClaudeAccess claude,
            com.zer0.connections.GoogleConnections google, GoogleConnectController googleConnect,
            com.zer0.connections.GoogleWorkspace workspace) {
        this.workspace = workspace;
        this.google = google;
        this.googleConnect = googleConnect;
        this.claude = claude;
        this.auth = auth;
        this.directory = directory;
    }

    /** Accepts or declines an invitation addressed to the signed-in person's Google email. */
    @org.springframework.web.bind.annotation.PostMapping("/me/invites/{action}")
    public ResponseEntity<String> invite(@org.springframework.web.bind.annotation.PathVariable String action,
            @org.springframework.web.bind.annotation.RequestParam(name = "tenant", required = false) String tenant,
            @org.springframework.web.bind.annotation.RequestParam(name = com.zer0.identity.WebSessions.CSRF_FIELD,
                    required = false) String csrf, HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty() || !com.zer0.identity.WebSessions.csrfValid(session.get(), csrf)
                || !session.get().user().signedIn() || tenant == null || !Roles.validSlug(tenant)) {
            return Html.page(HttpStatus.FORBIDDEN, "Not allowed",
                    "<p class=\"err\">Your session or this form has expired. Reload My access and try again.</p>");
        }
        Directory.AppUser user = session.get().user();
        if ("accept".equals(action)) {
            if (directory.acceptInvite(tenant, user.id(), user.email())) {
                org.slf4j.LoggerFactory.getLogger(MeController.class).info("User {} accepted the invite of {}",
                        user.id(), tenant);
            }
        } else if ("decline".equals(action)) {
            directory.cancelInvite(tenant, user.email());
        } else {
            return Html.page(HttpStatus.NOT_FOUND, "Not found", "<p>Not found.</p>");
        }
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(java.net.URI.create("/me")).body("");
    }

    /** SMA-225: disconnects one of the person's Claude connections. */
    @org.springframework.web.bind.annotation.PostMapping("/me/claude/disconnect")
    public ResponseEntity<String> disconnect(
            @org.springframework.web.bind.annotation.RequestParam(name = "grant", required = false) String grant,
            @org.springframework.web.bind.annotation.RequestParam(name = com.zer0.identity.WebSessions.CSRF_FIELD,
                    required = false) String csrf, HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty() || !com.zer0.identity.WebSessions.csrfValid(session.get(), csrf) || grant == null) {
            return Html.page(HttpStatus.FORBIDDEN, "Not allowed",
                    "<p class=\"err\">Your session or this form has expired. Reload My access and try again.</p>");
        }
        if (claude.revoke(grant, session.get().user().id())) {
            org.slf4j.LoggerFactory.getLogger(MeController.class).info("User {} disconnected Claude grant {}",
                    session.get().user().id(), grant);
        }
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(java.net.URI.create("/me")).body("");
    }

    @GetMapping("/me")
    public ResponseEntity<String> me(HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return Html.redirect(WebAuth.loginFor(request));
        }
        Directory.AppUser user = session.get().user();
        StringBuilder body = new StringBuilder();
        body.append("<p>Signed in as <b>").append(Html.e(user.email())).append("</b>")
                .append(user.name() == null ? "" : " (" + Html.e(user.name()) + ")")
                .append(". Your Zer0 id is <code>").append(Html.e(user.id())).append("</code>.</p>");
        var memberships = directory.memberships(user.id());
        body.append("<h2>Organisations</h2>");
        if (memberships.isEmpty()) {
            body.append("<p>You are not a member of any organisation yet, so the agents will not let you in. "
                    + "Ask an admin to invite you.</p>");
        } else {
            body.append("<table><tr><th>Organisation</th><th>Your role</th><th>Agents</th></tr>");
            for (Directory.Membership m : memberships) {
                Map<String, String> roles = directory.agentRoles(m.tenant(), user.id());
                StringBuilder agents = new StringBuilder();
                roles.forEach((agent, role) -> agents.append(Html.e(agent)).append(": ").append(Html.e(role)).append("<br>"));
                body.append("<tr><td>").append(Html.e(m.tenantName())).append(" <span class=\"note\">(")
                        .append(Html.e(m.tenant())).append(")</span></td><td>").append(Html.e(m.tenantRole()))
                        .append("</td><td>").append(roles.isEmpty() ? "none" : agents).append("</td></tr>");
            }
            body.append("</table>");
        }
        var invites = directory.invitesFor(user.email());
        if (!invites.isEmpty()) {
            body.append("<h2>Invitations</h2><table><tr><th>Organisation</th><th>Role</th><th></th></tr>");
            for (Directory.Membership i : invites) {
                body.append("<tr><td>").append(Html.e(i.tenantName())).append(" <span class=\"note\">(")
                        .append(Html.e(i.tenant())).append(")</span></td><td>").append(Html.e(i.tenantRole()))
                        .append("</td><td>");
                for (String action : new String[] {"accept", "decline"}) {
                    body.append("<form class=\"inline\" method=\"post\" action=\"/me/invites/").append(action)
                            .append("\">").append(Html.csrf(session.get()))
                            .append("<input type=\"hidden\" name=\"tenant\" value=\"").append(Html.e(i.tenant()))
                            .append("\"><button>").append(action.equals("accept") ? "Accept" : "Decline")
                            .append("</button></form> ");
                }
                body.append("</td></tr>");
            }
            body.append("</table>");
        }
        var links = directory.links(user.id());
        body.append("<h2>Slack</h2>");
        if (links.isEmpty()) {
            body.append("<p>No Slack account is linked yet. Message Zer0 in Slack: it sends you a one-time link to "
                    + "connect it (your Slack email must be this one).</p>");
        } else {
            body.append("<table><tr><th>Workspace</th><th>Slack user</th><th>Organisation</th></tr>");
            for (Directory.SlackLink l : links) {
                body.append("<tr><td>").append(Html.e(l.teamId())).append("</td><td>").append(Html.e(l.slackUserId()))
                        .append("</td><td>").append(Html.e(l.tenant() == null ? "-" : l.tenant())).append("</td></tr>");
            }
            body.append("</table>");
        }
        if (google.configured() && !memberships.isEmpty()) {
            googleSection(body, user, memberships, session.get());
        }
        var grants = claude.grants(user.id());
        body.append("<h2>Claude</h2>");
        if (grants.isEmpty()) {
            body.append("<p>No Claude connection. Add the connector <code>/mcp</code> of this site in Claude to use "
                    + "Zer0's agents there (your organisation's admin must allow it).</p>");
        } else {
            body.append("<table><tr><th>App</th><th>Organisation</th><th>Connected</th><th>Last used</th><th></th></tr>");
            for (var g : grants) {
                body.append("<tr><td>").append(Html.e(g.clientName())).append("</td><td>").append(Html.e(g.tenant()))
                        .append("</td><td>").append(Html.e(String.valueOf(g.createdAt().toLocalDate())))
                        .append("</td><td>").append(g.lastUsedAt() == null ? "-"
                                : Html.e(g.lastUsedAt().withNano(0).toLocalDateTime().toString().replace('T', ' ')))
                        .append("</td><td><form class=\"inline\" method=\"post\" action=\"/me/claude/disconnect\">")
                        .append(Html.csrf(session.get())).append("<input type=\"hidden\" name=\"grant\" value=\"")
                        .append(Html.e(g.id())).append("\"><button>Disconnect</button></form></td></tr>");
            }
            body.append("</table>");
        }
        boolean admin = memberships.stream().anyMatch(m -> Roles.manages(m.tenantRole()));
        return Html.page(HttpStatus.OK, "My access", body.toString(), Html.nav(admin));
    }

    /**
     * SMA-190: per organisation, the person's Google connection for agents: what agents may do with it, and a
     * connect, reconnect (when agents now use more than was granted) or disconnect control.
     */
    private void googleSection(StringBuilder body, Directory.AppUser user, java.util.List<Directory.Membership> ms,
            com.zer0.identity.WebSessions.Session session) {
        StringBuilder rows = new StringBuilder();
        for (Directory.Membership m : ms) {
            java.util.List<String> wanted = googleConnect.wanted(m.tenant());
            var c = google.find(m.tenant(), user.id());
            String domain = directory.tenant(m.tenant()).map(Directory.Tenant::googleDomain).orElse(null);
            if (c.isEmpty() && (wanted.isEmpty() || workspace.covers(m.tenant(), domain, user.email()))) {
                continue; // nothing to connect, or the organisation's Workspace access already covers this person
            }
            String connectLink = "/me/google/connect?tenant=" + java.net.URLEncoder.encode(m.tenant(),
                    java.nio.charset.StandardCharsets.UTF_8);
            rows.append("<tr><td>").append(Html.e(m.tenantName())).append("</td><td>");
            if (c.isPresent()) {
                rows.append(Html.e(c.get().googleEmail())).append("<br><span class=\"note\">since ")
                        .append(Html.e(String.valueOf(c.get().connectedAt().toLocalDate()))).append("</span>");
            } else {
                rows.append("not connected");
            }
            java.util.List<String> granted = c.map(com.zer0.connections.GoogleConnections.Connection::zer0Scopes)
                    .orElse(java.util.List.of());
            java.util.List<String> shown = c.isPresent() ? granted : wanted;
            rows.append("</td><td>").append(shown.stream()
                    .map(sc -> Html.e(com.zer0.connections.GoogleLending.LABELS.getOrDefault(sc, sc)))
                    .collect(java.util.stream.Collectors.joining("<br>"))).append("</td><td>");
            java.util.List<String> missing = wanted.stream().filter(w -> !granted.contains(w)).toList();
            if (c.isEmpty()) {
                rows.append("<a href=\"").append(Html.e(connectLink)).append("\"><b>Connect Google</b></a>");
            } else {
                if (!missing.isEmpty()) {
                    rows.append("<a href=\"").append(Html.e(connectLink))
                            .append("\"><b>Allow more</b></a> <span class=\"note\">agents now also want to ")
                            .append(Html.e(missing.stream().map(sc -> com.zer0.connections.GoogleLending.LABELS
                                    .getOrDefault(sc, sc)).collect(java.util.stream.Collectors.joining(", "))))
                            .append("</span> ");
                }
                rows.append("<form class=\"inline\" method=\"post\" action=\"/me/google/disconnect\">")
                        .append(Html.csrf(session)).append("<input type=\"hidden\" name=\"tenant\" value=\"")
                        .append(Html.e(m.tenant())).append("\"><button>Disconnect</button></form>");
            }
            rows.append("</td></tr>");
        }
        if (rows.isEmpty()) {
            return; // no organisation has agents that use Google, and nothing is connected
        }
        body.append("<h2 id=\"google\">Google</h2><p>Agents act on your Gmail, Drive or Calendar only through this "
                + "connection, only for what their link allows, and only when you ask them.</p>")
                .append("<table><tr><th>Organisation</th><th>Connection</th><th>Agents may</th><th></th></tr>")
                .append(rows).append("</table>");
    }
}
