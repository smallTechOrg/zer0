package com.zer0.web;

import com.zer0.identity.AgentLinks;
import com.zer0.identity.Directory;
import com.zer0.identity.OidcClients;
import com.zer0.identity.Roles;
import com.zer0.identity.WebSessions;
import com.zer0.mcp.AgentRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The agent links page (identity contract v1.1, spec/identity.md › "Agent links page"): tenant owners and admins
 * allow one agent to act for a person with another agent, with only the scopes ticked. CSRF on every POST; every
 * change is audit-logged by {@link AgentLinks}.
 */
@RestController
public class AgentLinksPageController {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'");
    private static final Map<String, String> MESSAGES = Map.of(
            "added", "Link added. It is off until you tick its scopes and enable it.",
            "saved", "Saved.",
            "exists", "That link already exists.",
            "same", "An agent cannot be linked to itself.",
            "unknown-agent", "The source must be a registered OIDC client, and links between two agents need both to be MCP agents too.",
            "bad-scope", "Only the scopes the target agent offers can be ticked.",
            "not-found", "That link does not exist.",
            "bad-input", "Some values were not valid.");

    private final WebAuth auth;
    private final Directory directory;
    private final AgentLinks links;
    private final OidcClients clients;
    private final AgentRegistry agents;

    public AgentLinksPageController(WebAuth auth, Directory directory, AgentLinks links, OidcClients clients,
            AgentRegistry agents) {
        this.auth = auth;
        this.directory = directory;
        this.links = links;
        this.clients = clients;
        this.agents = agents;
    }

    /** The agents that can be linked: registered OIDC clients (they authenticate the exchange) that are MCP agents. */
    List<String> linkableAgents() {
        List<String> mcp = agents.servers();
        return clients.all().stream().map(OidcClients.Client::clientId).filter(mcp::contains).sorted().toList();
    }

    /**
     * Link sources: the linkable agents and, when a connection (github, google) can be a target, every registered OIDC
     * client: the exchange authenticates the OIDC client, not an MCP server (code0 borrows GitHub this way).
     */
    List<String> linkSources(List<String> linkable) {
        if (!hasConnectionTarget(linkable)) {
            return linkable;
        }
        return clients.all().stream().map(OidcClients.Client::clientId).sorted().toList();
    }

    private boolean hasConnectionTarget(List<String> linkable) {
        return targets(linkable).stream().anyMatch(CONNECTIONS::contains);
    }

    private static final List<String> CONNECTIONS = List.of(com.zer0.connections.GitHubLending.TARGET,
            com.zer0.connections.GoogleLending.TARGET, com.zer0.connections.FigmaLending.TARGET,
            com.zer0.connections.LinkedInLending.TARGET);

    /**
     * Link targets: the linkable agents, plus connections Zer0 lends when they are offered: github (SMA-202), google
     * (SMA-190), figma (C.6) and linkedin (C.7).
     */
    List<String> targets(List<String> linkable) {
        List<String> out = new java.util.ArrayList<>(linkable);
        java.util.Map<String, List<String>> offered = links.offeredScopes();
        for (String connection : CONNECTIONS) {
            if (offered.containsKey(connection) && !out.contains(connection)) {
                out.add(connection);
            }
        }
        return out;
    }

    private Optional<ResponseEntity<String>> refuse(Optional<WebSessions.Session> session, String tenant) {
        if (!Roles.validSlug(tenant) || !auth.managesTenant(session.get(), tenant)) {
            return Optional.of(Html.page(HttpStatus.FORBIDDEN, "Not allowed", "<p>You are not an admin here.</p>",
                    Html.nav(auth.managesAny(session.get()))));
        }
        return Optional.empty();
    }

    @GetMapping("/admin/t/{tenant}/agent-links")
    public ResponseEntity<String> page(@PathVariable String tenant,
            @RequestParam(name = "msg", required = false) String msg, HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return Html.redirect(WebAuth.loginFor(request));
        }
        var refused = refuse(session, tenant);
        if (refused.isPresent()) {
            return refused.get();
        }
        WebSessions.Session s = session.get();
        Directory.Tenant t = directory.tenant(tenant).orElseThrow();
        String action = "/admin/t/" + Html.e(tenant) + "/agent-links";
        Map<String, List<String>> offered = links.offeredScopes();
        StringBuilder b = new StringBuilder();
        String text = msg == null ? null : MESSAGES.get(msg);
        if (text != null) {
            b.append("<p class=\"note\"><b>").append(Html.e(text)).append("</b></p>");
        }
        b.append("<p><a href=\"/admin/t/").append(Html.e(tenant)).append("\">← ").append(Html.e(t.name()))
                .append("</a></p>");

        List<AgentLinks.Link> all = links.all(tenant);
        if (all.isEmpty()) {
            b.append("<p>No agent links yet: no agent can act for a person with another agent.</p>");
        } else {
            b.append("<table><tr><th>Link</th><th>Scopes</th><th>Enabled</th><th>Last changed</th></tr>");
            for (AgentLinks.Link l : all) {
                String hidden = Html.csrf(s) + hidden("source", l.source()) + hidden("target", l.target());
                b.append("<tr><td>").append(Html.e(l.source())).append(" → ").append(Html.e(l.target()))
                        .append("</td><td><form method=\"post\" action=\"").append(action).append("\">").append(hidden)
                        .append(hidden("action", "scopes"));
                List<String> choices = new java.util.ArrayList<>(offered.getOrDefault(l.target(), List.of()));
                l.scopes().stream().filter(sc -> !choices.contains(sc)).forEach(choices::add);
                if (choices.isEmpty()) {
                    b.append("<span class=\"note\">").append(Html.e(l.target()))
                            .append(" offers no scopes (ZER0_AGENT_LINK_SCOPES).</span>");
                } else {
                    for (String sc : choices) {
                        b.append("<label><input type=\"checkbox\" name=\"scope\" value=\"").append(Html.e(sc))
                                .append("\"").append(l.scopes().contains(sc) ? " checked" : "").append("> ")
                                .append(Html.e(sc)).append("</label><br>");
                    }
                    b.append("<button>Save scopes</button>");
                }
                b.append("</form></td><td>").append(l.enabled() ? "yes" : "no")
                        .append(" <form class=\"inline\" method=\"post\" action=\"").append(action).append("\">")
                        .append(hidden).append(hidden("action", l.enabled() ? "disable" : "enable"))
                        .append("<button>").append(l.enabled() ? "Disable" : "Enable").append("</button></form>")
                        .append("</td><td>").append(Html.e(l.updatedByEmail() == null ? "-" : l.updatedByEmail()))
                        .append("<br><span class=\"note\">")
                        .append(l.updatedAt() == null ? "" : Html.e(WHEN.format(l.updatedAt()
                                .atZoneSameInstant(java.time.ZoneOffset.UTC))))
                        .append("</span></td></tr>");
            }
            b.append("</table>");
        }
        List<String> sources = all.stream().map(AgentLinks.Link::source).distinct().toList();
        b.append("<p class=\"note\">");
        for (String source : sources.isEmpty() ? List.of("the source agent") : sources) {
            b.append("A link lets ").append(Html.e(source)).append(" act for a person who has access to both agents, "
                    + "with only the scopes ticked. ");
        }
        b.append("Zer0 checks the person's roles on every call.</p>");

        b.append("<h2>Add link</h2>");
        List<String> linkable = linkableAgents();
        List<String> linkSources = linkSources(linkable);
        if (linkSources.isEmpty() || (targets(linkable).size() < 2 && !hasConnectionTarget(linkable))) {
            b.append("<p>Links need two agents that are both registered OIDC clients (ZER0_OIDC_CLIENTS) and MCP "
                    + "agents (ZER0_MCP_SERVERS), or a registered OIDC client and a connection Zer0 lends (github, "
                    + "google, figma" + (links.offeredScopes().containsKey(com.zer0.connections.LinkedInLending.TARGET)
                    ? ", linkedin" : "") + "). Linkable now: ")
                    .append(linkable.isEmpty() ? "none" : Html.e(String.join(", ", linkable))).append(".</p>");
        } else {
            b.append("<form method=\"post\" action=\"").append(action).append("\">").append(Html.csrf(s))
                    .append(hidden("action", "add")).append("Source (the calling agent) ")
                    .append(select("source", linkSources)).append(" → target ").append(select("target", targets(linkable)))
                    .append(" <button>Add link</button></form><p class=\"note\">Scopes offered by each target: ");
            if (offered.isEmpty()) {
                b.append("none configured (ZER0_AGENT_LINK_SCOPES).");
            } else {
                b.append(Html.e(String.join("; ", offered.entrySet().stream()
                        .map(e -> e.getKey() + ": " + String.join(" ", e.getValue())).toList()))).append('.');
            }
            b.append("</p>");
        }
        return Html.page(HttpStatus.OK, "Agent links · " + t.name(), b.toString(), Html.nav(true));
    }

    @PostMapping("/admin/t/{tenant}/agent-links")
    public ResponseEntity<String> change(@PathVariable String tenant, @RequestParam MultiValueMap<String, String> form,
            HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty() || !WebSessions.csrfValid(session.get(), form.getFirst(WebSessions.CSRF_FIELD))) {
            return Html.page(HttpStatus.FORBIDDEN, "Not allowed",
                    "<p class=\"err\">Your session or this form has expired. Go back, reload and try again.</p>");
        }
        var refused = refuse(session, tenant);
        if (refused.isPresent()) {
            return refused.get();
        }
        String by = session.get().user().id();
        String source = form.getFirst("source");
        String target = form.getFirst("target");
        if (!Roles.validAgentName(source) || !Roles.validAgentName(target)) {
            return back(tenant, "bad-input");
        }
        AgentLinks.Change result;
        switch (String.valueOf(form.getFirst("action"))) {
            case "add" -> {
                if (source.equals(target)) {
                    return back(tenant, "same");
                }
                List<String> linkable = linkableAgents();
                List<String> targets = targets(linkable);
                boolean validSource = CONNECTIONS.contains(target) ? linkSources(linkable).contains(source)
                        : linkable.contains(source);
                if (!validSource || !targets.contains(target)) {
                    return back(tenant, "unknown-agent");
                }
                result = links.add(tenant, source, target, by);
                return back(tenant, switch (result) {
                    case DONE -> "added";
                    case EXISTS -> "exists";
                    default -> "bad-input";
                });
            }
            case "enable" -> result = links.setEnabled(tenant, source, target, true, by);
            case "disable" -> result = links.setEnabled(tenant, source, target, false, by);
            case "scopes" -> {
                List<String> scopes = form.getOrDefault("scope", List.of()).stream().filter(v -> v != null && !v.isBlank())
                        .distinct().toList();
                result = links.setScopes(tenant, source, target, scopes, by);
            }
            default -> {
                return back(tenant, "bad-input");
            }
        }
        return back(tenant, switch (result) {
            case DONE -> "saved";
            case NOT_FOUND -> "not-found";
            case INVALID -> "bad-scope";
            case EXISTS -> "exists";
        });
    }

    private static ResponseEntity<String> back(String tenant, String msg) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .location(java.net.URI.create("/admin/t/" + tenant + "/agent-links?msg=" + msg)).body("");
    }

    private static String hidden(String name, String value) {
        return "<input type=\"hidden\" name=\"" + Html.e(name) + "\" value=\"" + Html.e(value) + "\">";
    }

    private static String select(String name, List<String> options) {
        StringBuilder s = new StringBuilder("<select name=\"").append(Html.e(name)).append("\">");
        options.forEach(o -> s.append("<option value=\"").append(Html.e(o)).append("\">").append(Html.e(o))
                .append("</option>"));
        return s.append("</select>").toString();
    }
}
