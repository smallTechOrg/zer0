package com.zer0.web;

import com.zer0.connections.Connections;
import com.zer0.connections.GitHubApp;
import com.zer0.identity.Directory;
import com.zer0.identity.Roles;
import com.zer0.identity.WebSessions;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /admin/t/<tenant>/connections} (SMA-202): owners and admins connect the tenant's GitHub organisation by
 * installing Zer0's GitHub App, or disconnect it. GitHub returns to {@code /admin/connections/github/callback} (the
 * app's callback URL, with "request user authorization during installation" on) with {@code installation_id},
 * {@code code} and our {@code state}. The state binds the round trip to this browser session and tenant (HMAC with the
 * session's CSRF secret, 15 minutes). Zer0 then checks with the code that the installer can see that installation, so
 * nobody can attach an installation they do not control.
 */
@RestController
public class ConnectionsPageController {

    static final String CALLBACK = "/admin/connections/github/callback";
    private static final long STATE_SECONDS = 900;
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'");

    private static final Map<String, String> MESSAGES = Map.ofEntries(
            Map.entry("connected", "GitHub is connected."),
            Map.entry("disconnected", "GitHub is disconnected. Agents can no longer borrow GitHub access. To remove the app from "
                    + "GitHub too, uninstall it in the organisation's settings."),
            Map.entry("expired", "That connect attempt expired or came from another browser. Start again."),
            Map.entry("not-yours", "GitHub says the person who installed the app cannot see that installation. Nothing changed."),
            Map.entry("taken", "That GitHub installation is connected to another tenant. Nothing changed."),
            Map.entry("cancelled", "Nothing was connected."),
            Map.entry("github-error", "GitHub could not be reached or refused. Try again."),
            Map.entry("workspace-on", "Google Workspace access is on. Agents with a link to google now act as the person asking."),
            Map.entry("workspace-none", "Google did not allow any scope yet. Approve Zer0's client ID in the Google Admin console "
                    + "(it can take a few minutes to apply), then check again."),
            Map.entry("workspace-off", "Google Workspace access is off. Agents can no longer act as people in your Workspace."),
            Map.entry("workspace-domain", "Set the organisation's Google domain first, and check while signed in with an email in "
                    + "that domain."),
            Map.entry("workspace-error", "Zer0 could not reach Google or sign for its Workspace account. Try again."));

    private final WebAuth auth;
    private final Directory directory;
    private final Connections connections;
    private final GitHubApp github;
    private final Clock clock;
    private com.zer0.connections.GoogleWorkspace workspace;

    @Autowired
    public ConnectionsPageController(WebAuth auth, Directory directory, Connections connections, GitHubApp github,
            com.zer0.connections.GoogleWorkspace workspace) {
        this(auth, directory, connections, github, Clock.systemUTC());
        this.workspace = workspace;
    }

    ConnectionsPageController(WebAuth auth, Directory directory, Connections connections, GitHubApp github,
            Clock clock) {
        this.auth = auth;
        this.directory = directory;
        this.connections = connections;
        this.github = github;
        this.clock = clock;
    }

    private Optional<ResponseEntity<String>> refuse(WebSessions.Session session, String tenant) {
        if (!Roles.validSlug(tenant) || !auth.managesTenant(session, tenant)) {
            return Optional.of(Html.page(HttpStatus.FORBIDDEN, "Not allowed", "<p>You are not an admin here.</p>",
                    Html.nav(auth.managesAny(session))));
        }
        return Optional.empty();
    }

    @GetMapping("/admin/t/{tenant}/connections")
    public ResponseEntity<String> page(@PathVariable String tenant,
            @RequestParam(name = "msg", required = false) String msg, HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return Html.redirect(WebAuth.loginFor(request));
        }
        var refused = refuse(session.get(), tenant);
        if (refused.isPresent()) {
            return refused.get();
        }
        WebSessions.Session s = session.get();
        Directory.Tenant t = directory.tenant(tenant).orElseThrow();
        String base = "/admin/t/" + Html.e(tenant);
        StringBuilder b = new StringBuilder();
        String text = msg == null ? null : MESSAGES.get(msg);
        if (text != null) {
            b.append("<p class=\"note\"><b>").append(Html.e(text)).append("</b></p>");
        }
        b.append("<p><a href=\"").append(base).append("\">← ").append(Html.e(t.name())).append("</a></p>");
        b.append("<h2>GitHub</h2>");
        Optional<Connections.Connection> c = connections.find(tenant, Connections.GITHUB);
        if (!github.configured()) {
            b.append("<p>Zer0's GitHub App is not set up on this server. Missing: ")
                    .append(Html.e(String.join(", ", github.settings().missing()))).append(".</p>");
        } else if (c.isPresent()) {
            b.append("<p>Connected to <b>").append(Html.e(c.get().accountLogin())).append("</b> (installation ")
                    .append(Html.e(c.get().externalId())).append("), by ")
                    .append(Html.e(c.get().connectedByEmail() == null ? "-" : c.get().connectedByEmail()))
                    .append(c.get().connectedAt() == null ? "" : ", " + Html.e(WHEN.format(c.get().connectedAt()
                            .atZoneSameInstant(ZoneOffset.UTC))))
                    .append(".</p><form method=\"post\" action=\"").append(base).append("/connections\">")
                    .append(Html.csrf(s)).append("<input type=\"hidden\" name=\"action\" value=\"disconnect\">")
                    .append("<button>Disconnect</button></form>");
        } else {
            b.append("<p>Not connected. Connecting installs Zer0's GitHub App on your organisation (an organisation "
                    + "owner must approve it); pick the repositories it may see.</p><p><a href=\"")
                    // A link, not a form: the page's CSP (form-action 'self') would block a POST redirecting to GitHub.
                    .append(Html.e(github.installUrl(state(s, tenant)))).append("\"><b>Connect GitHub</b></a></p>");
        }
        b.append("<p class=\"note\">Agents borrow GitHub through Zer0, never with their own keys: enable an agent link "
                + "to <b>github</b> on <a href=\"").append(base).append("/agent-links\">Agent links</a> with "
                + "github:read (code, issues, pull requests), and only if wanted github:write (comments and issues), "
                + "github:code.write (push branches and open pull requests) or github:repo.create (create "
                + "repositories). Write scopes work only for people with the editor role on that agent. Each token "
                + "lasts at most an hour.</p>");
        workspaceSection(b, base, t, s);
        return Html.page(HttpStatus.OK, "Connections · " + t.name(), b.toString(), Html.nav(true));
    }

    /**
     * SMA-190: Google Workspace through Zer0's delegation identity. One approval by the Workspace admin in the Google
     * Admin console; no employee does anything.
     */
    private void workspaceSection(StringBuilder b, String base, Directory.Tenant t, WebSessions.Session s) {
        b.append("<h2>Google Workspace</h2>");
        if (workspace == null || !workspace.configured()) {
            b.append("<p>Zer0's Google Workspace access is not set up on this server.</p>");
            return;
        }
        java.util.Set<String> approved = workspace.approved(t.slug());
        String form = "<form class=\"inline\" method=\"post\" action=\"" + base + "/connections\">" + Html.csrf(s);
        if (approved.isEmpty()) {
            b.append("<p>Off. Turning it on lets agents act as the person asking in Gmail, Drive, Sheets and Calendar "
                    + "(only what each agent's link allows). Nobody else in your team does anything.</p>");
        } else {
            b.append("<p>On for <b>").append(Html.e(t.googleDomain())).append("</b>").append(workspace.checkedAt(t.slug())
                    .map(at -> ", checked " + Html.e(WHEN.format(at.atZone(ZoneOffset.UTC)))).orElse(""))
                    .append(". Approved: ").append(Html.e(String.join(", ", approved.stream()
                            .map(g -> g.replace("https://www.googleapis.com/auth/", "")).toList()))).append(".</p>");
        }
        b.append("<ol><li>In the <a href=\"https://admin.google.com/ac/owl/domainwidedelegation\">Google Admin console "
                + "› Security › API controls › Domain-wide delegation</a>, add a new API client (a Workspace super admin "
                + "does this once).</li><li>Client ID: <code>").append(Html.e(workspace.clientId()))
                .append("</code></li><li>OAuth scopes (paste as is):<br><code>")
                .append(Html.e(com.zer0.connections.GoogleWorkspace.scopeList())).append("</code></li>"
                        + "<li>Then check here: Zer0 tries each scope as you (").append(Html.e(s.user().email()))
                .append(").</li></ol><p>").append(form)
                .append("<input type=\"hidden\" name=\"action\" value=\"workspace-check\"><button>")
                .append(approved.isEmpty() ? "Check and turn on" : "Check again").append("</button></form>");
        if (!approved.isEmpty()) {
            b.append(" ").append(form).append("<input type=\"hidden\" name=\"action\" value=\"workspace-off\">"
                    + "<button>Turn off</button></form>");
        }
        b.append("</p><p class=\"note\">Only people whose email is in ").append(Html.e(t.googleDomain() == null
                ? "your Google domain" : t.googleDomain())).append(" are covered. Agents also need a link to "
                + "<b>google</b> on <a href=\"").append(base).append("/agent-links\">Agent links</a>. Each token lasts "
                + "at most an hour.</p>");
    }

    @PostMapping("/admin/t/{tenant}/connections")
    public ResponseEntity<String> change(@PathVariable String tenant, @RequestParam MultiValueMap<String, String> form,
            HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty() || !WebSessions.csrfValid(session.get(), form.getFirst(WebSessions.CSRF_FIELD))) {
            return Html.page(HttpStatus.FORBIDDEN, "Not allowed",
                    "<p class=\"err\">Your session or this form has expired. Go back, reload and try again.</p>");
        }
        var refused = refuse(session.get(), tenant);
        if (refused.isPresent()) {
            return refused.get();
        }
        String action = String.valueOf(form.getFirst("action"));
        if (workspace != null && "workspace-check".equals(action)) {
            Directory.Tenant t = directory.tenant(tenant).orElseThrow();
            String me = session.get().user().email();
            if (!com.zer0.connections.GoogleWorkspace.inDomain(t.googleDomain(), me)) {
                return back(tenant, "workspace-domain");
            }
            try {
                return back(tenant, workspace.check(tenant, me, session.get().user().id()).isEmpty()
                        ? "workspace-none" : "workspace-on");
            } catch (com.zer0.connections.GoogleWorkspace.Refused e) {
                return back(tenant, "workspace-error");
            }
        }
        if (workspace != null && "workspace-off".equals(action)) {
            workspace.turnOff(tenant, session.get().user().id());
            return back(tenant, "workspace-off");
        }
        if ("disconnect".equals(action)) {
            connections.find(tenant, Connections.GITHUB).ifPresent(c -> {
                connections.disconnect(tenant, Connections.GITHUB, session.get().user().id());
                try {
                    github.forget(Long.parseLong(c.externalId()));
                } catch (NumberFormatException ignored) {
                    // stored ids are numeric; nothing cached otherwise
                }
            });
            return back(tenant, "disconnected");
        }
        return back(tenant, null);
    }

    @GetMapping(CALLBACK)
    public ResponseEntity<String> callback(@RequestParam(name = "installation_id", required = false) String installation,
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "state", required = false) String state, HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return Html.redirect(WebAuth.loginFor(request));
        }
        Optional<String> tenant = verifyState(session.get(), state);
        if (tenant.isEmpty()) {
            return Html.page(HttpStatus.BAD_REQUEST, "Connect GitHub", "<p class=\"err\">" + Html.e(MESSAGES.get("expired"))
                    + "</p>", Html.nav(auth.managesAny(session.get())));
        }
        var refused = refuse(session.get(), tenant.get());
        if (refused.isPresent()) {
            return refused.get();
        }
        if (installation == null || !installation.matches("[0-9]{1,19}") || code == null || code.isBlank()) {
            return back(tenant.get(), "cancelled");
        }
        long id = Long.parseLong(installation);
        try {
            if (!github.personSeesInstallation(code, id)) {
                return back(tenant.get(), "not-yours");
            }
            Optional<GitHubApp.Installation> inst = github.installation(id);
            if (inst.isEmpty()) {
                return back(tenant.get(), "not-yours");
            }
            Connections.Result r = connections.connect(tenant.get(), Connections.GITHUB, installation,
                    inst.get().accountLogin(), session.get().user().id());
            return back(tenant.get(), r == Connections.Result.DONE ? "connected" : "taken");
        } catch (GitHubApp.GitHubException e) {
            return back(tenant.get(), "github-error");
        }
    }

    /** {@code tenant.expiry.mac}: HMAC-SHA256 with the session's CSRF secret over {@code tenant.expiry}. */
    String state(WebSessions.Session session, String tenant) {
        String body = tenant + "." + (clock.instant().getEpochSecond() + STATE_SECONDS);
        return body + "." + mac(session.csrf(), body);
    }

    Optional<String> verifyState(WebSessions.Session session, String state) {
        if (state == null) {
            return Optional.empty();
        }
        String[] parts = state.split("\\.");
        if (parts.length != 3 || !Roles.validSlug(parts[0]) || !parts[1].matches("[0-9]{1,12}")) {
            return Optional.empty();
        }
        String body = parts[0] + "." + parts[1];
        if (!java.security.MessageDigest.isEqual(mac(session.csrf(), body).getBytes(StandardCharsets.UTF_8),
                parts[2].getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }
        if (Long.parseLong(parts[1]) < clock.instant().getEpochSecond()) {
            return Optional.empty();
        }
        return Optional.of(parts[0]);
    }

    private static String mac(String key, String body) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(("zer0-connect:" + key).getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(m.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static ResponseEntity<String> back(String tenant, String msg) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(java.net.URI.create("/admin/t/" + tenant
                + "/connections" + (msg == null ? "" : "?msg=" + msg))).body("");
    }
}
