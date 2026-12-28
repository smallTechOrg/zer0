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
 * installing Zer0's GitHub App, or disconnect it; and (SMA-219) paste a Trello Power-Up API key and token. GitHub returns to {@code /admin/connections/github/callback} (the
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
            Map.entry("workspace-error", "Zer0 could not reach Google or sign for its Workspace account. Try again."),
            Map.entry("figma-connected", "Figma is connected. Agents with a link to figma can now read through it."),
            Map.entry("figma-removed", "Figma is disconnected. Agents can no longer borrow Figma access. To stop the token "
                    + "in Figma too, revoke it in Figma's settings."),
            Map.entry("figma-empty", "Paste a Figma personal access token first. Nothing changed."),
            Map.entry("figma-rejected", "Figma did not accept that token (check it is complete, not expired, and has the "
                    + "current_user:read scope). Nothing changed."),
            Map.entry("figma-error", "Figma could not be reached. Try again. Nothing changed."),
            Map.entry("trello-connected", "Trello is connected."),
            Map.entry("trello-disconnected", "Trello is disconnected. Agents can no longer borrow it. To stop the token "
                    + "in Trello too, revoke it in your Trello account settings under Applications."));

    /** Trello's page that hands out a token for an API key; the key is appended in the browser. */
    static final String TRELLO_AUTHORIZE = "https://trello.com/1/authorize?expiration=never&scope=read,write"
            + "&response_type=token&name=Zer0&key=";
    private static final java.time.Duration EXPIRY_WARNING = java.time.Duration.ofDays(14);

    /**
     * Builds the "Get a token" link from the key as it is typed, so the key never leaves the browser before Connect.
     * A constant: the page CSP allows exactly this script by hash.
     */
    static final String TRELLO_SCRIPT = "(function(){var k=document.getElementById('trello-key'),"
            + "a=document.getElementById('trello-authorize'),w=document.getElementById('trello-authorize-wait');"
            + "if(!k||!a)return;var b=a.getAttribute('href');function u(){var v=k.value.trim();"
            + "a.href=b+encodeURIComponent(v);a.hidden=!v;if(w)w.hidden=!!v;}"
            + "k.addEventListener('input',u);u();})();";

    private final WebAuth auth;
    private final Directory directory;
    private final Connections connections;
    private final GitHubApp github;
    private final Clock clock;
    private com.zer0.connections.GoogleWorkspace workspace;
    private com.zer0.connections.TrelloConnections trello;
    private com.zer0.connections.FigmaConnections figma;

    @Autowired
    public ConnectionsPageController(WebAuth auth, Directory directory, Connections connections, GitHubApp github,
            com.zer0.connections.GoogleWorkspace workspace, com.zer0.connections.TrelloConnections trello,
            com.zer0.connections.FigmaConnections figma) {
        this(auth, directory, connections, github, Clock.systemUTC());
        this.workspace = workspace;
        this.trello = trello;
        this.figma = figma;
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
        return render(tenant, session.get(), msg == null ? null : MESSAGES.get(msg), null, HttpStatus.OK);
    }

    /** The page, with an optional note on top and an optional Trello error (a failed connect, shown in place). */
    private ResponseEntity<String> render(String tenant, WebSessions.Session s, String text, String trelloError,
            HttpStatus status) {
        Directory.Tenant t = directory.tenant(tenant).orElseThrow();
        String base = "/admin/t/" + Html.e(tenant);
        StringBuilder b = new StringBuilder();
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
        figmaSection(b, base, tenant, s);
        boolean form = trelloSection(b, base, tenant, s, trelloError);
        return Html.page(status, "Connections · " + t.name(), b.toString(), Html.nav(true), form ? TRELLO_SCRIPT : null);
    }

    /**
     * SMA-219: the tenant's Trello connection, a Power-Up API key and a never-expiring token pasted here. The key and
     * token are never written back into the page. Returns whether the connect form is shown (it needs the script).
     */
    private boolean trelloSection(StringBuilder b, String base, String tenant, WebSessions.Session s, String error) {
        b.append("<h2>Trello</h2>");
        if (trello == null || !trello.configured()) {
            b.append("<p>Trello connections are not set up on this server (ZER0_GOOGLE_CONNECTIONS_KEY is missing)."
                    + "</p>");
            return false;
        }
        Optional<com.zer0.connections.TrelloConnections.Status> c = trello.find(tenant);
        String disconnect = "<form method=\"post\" action=\"" + base + "/connections\">" + Html.csrf(s)
                + "<input type=\"hidden\" name=\"action\" value=\"trello-disconnect\"><button>Disconnect</button>"
                + "</form>";
        if (c.isPresent()) {
            var x = c.get();
            if (x.broken()) {
                b.append("<p class=\"err\"><b>Trello refused the connection: ").append(Html.e(x.brokenReason()))
                        .append(". Reconnect.</b></p>");
            }
            b.append("<p>").append(x.broken() ? "Was connected" : "Connected").append(" to <b>")
                    .append(Html.e(x.username())).append("</b>, by ")
                    .append(Html.e(x.connectedByEmail() == null ? "-" : x.connectedByEmail()))
                    .append(x.connectedAt() == null ? "" : ", " + Html.e(when(x.connectedAt()))).append(".<br>Token: ")
                    .append(expiry(x.tokenExpiresAt())).append(".<br>Last checked with Trello: ")
                    .append(x.verifiedAt() == null ? "never" : Html.e(when(x.verifiedAt()))).append(".</p>");
            if (!x.broken()) {
                b.append(disconnect);
                trelloNote(b, base);
                return false;
            }
        }
        if (error != null) {
            b.append("<p class=\"err\"><b>").append(Html.e(error)).append("</b></p>");
        }
        if (c.isEmpty()) {
            b.append("<p>Not connected.</p>");
        }
        b.append("<ol><li>Open <a href=\"https://trello.com/power-ups/admin\" target=\"_blank\" rel=\"noopener\">"
                + "trello.com/power-ups/admin</a>, make a Power-Up (or open one) and copy its API key.</li>"
                + "<li>Paste the key below, then open <a id=\"trello-authorize\" href=\"")
                .append(Html.e(TRELLO_AUTHORIZE)).append("\" target=\"_blank\" rel=\"noopener\" hidden>"
                        + "Get a token that never expires</a><span id=\"trello-authorize-wait\">the link to get a "
                        + "token (it appears once the key is pasted)</span><noscript> "
                        + "<code>").append(Html.e(TRELLO_AUTHORIZE)).append("</code> followed by the key</noscript>. "
                        + "Allow, and copy the token Trello shows.</li><li>Paste the token and connect.</li></ol>")
                .append("<form method=\"post\" action=\"").append(base).append("/connections\">").append(Html.csrf(s))
                .append("<input type=\"hidden\" name=\"action\" value=\"trello-connect\">"
                        + "<p><label>API key <input id=\"trello-key\" name=\"trello_key\" type=\"text\" "
                        + "autocomplete=\"off\" spellcheck=\"false\" size=\"40\" required></label></p>"
                        + "<p><label>Token <input name=\"trello_token\" type=\"password\" autocomplete=\"off\" "
                        + "size=\"40\" required></label></p><button>")
                .append(c.isPresent() ? "Reconnect Trello" : "Connect Trello").append("</button></form>");
        if (c.isPresent()) {
            b.append("<p>").append(disconnect).append("</p>");
        }
        trelloNote(b, base);
        return true;
    }

    private static void trelloNote(StringBuilder b, String base) {
        b.append("<p class=\"note\">Agents borrow Trello through Zer0, never with their own keys: enable an agent "
                + "link to <b>trello</b> on <a href=\"").append(base).append("/agent-links\">Agent links</a> with "
                + "trello:read, and only if wanted trello:write (changes, for people with the editor role on that "
                + "agent). Trello cannot limit a token, so Zer0 lends the same token for both and the agent keeps to "
                + "the scope.</p>");
    }

    private String expiry(java.time.OffsetDateTime at) {
        if (at == null) {
            return "never expires";
        }
        java.time.Instant now = clock.instant();
        if (!at.toInstant().isAfter(now)) {
            return "<span class=\"err\">expired " + Html.e(when(at)) + "</span>";
        }
        if (at.toInstant().isBefore(now.plus(EXPIRY_WARNING))) {
            return "<span class=\"err\">expires " + Html.e(when(at)) + ", in less than 14 days. Reconnect with a "
                    + "token that never expires.</span>";
        }
        return "expires " + Html.e(when(at));
    }

    private static String when(java.time.OffsetDateTime at) {
        return WHEN.format(at.atZoneSameInstant(ZoneOffset.UTC));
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

    /**
     * C.7: the tenant's Figma connection, a personal access token the admin pastes (no Figma OAuth app yet). The token
     * is never shown again; the page shows only the Figma account it belongs to.
     */
    private void figmaSection(StringBuilder b, String base, String tenant, WebSessions.Session s) {
        b.append("<h2>Figma</h2>");
        if (figma == null || !figma.configured()) {
            b.append("<p>Zer0's Figma connection is not set up on this server (no connections key).</p>");
            return;
        }
        Optional<com.zer0.connections.FigmaConnections.Connection> c = figma.find(tenant);
        if (c.isPresent()) {
            b.append("<p>Connected as <b>").append(Html.e(c.get().account() == null ? "an unnamed Figma account"
                    : c.get().account())).append("</b>, by ")
                    .append(Html.e(c.get().connectedByEmail() == null ? "-" : c.get().connectedByEmail()))
                    .append(c.get().connectedAt() == null ? "" : ", " + Html.e(WHEN.format(c.get().connectedAt()
                            .atZoneSameInstant(ZoneOffset.UTC))))
                    .append(c.get().lastUsedAt() == null ? "" : ". Last lent " + Html.e(WHEN.format(c.get().lastUsedAt()
                            .atZoneSameInstant(ZoneOffset.UTC))))
                    .append(".</p>");
        } else {
            b.append("<p>Not connected. Agents read your Figma files through a personal access token you paste here "
                    + "(Figma › Settings › Security › Personal access tokens). Give it read scopes only: "
                    + "current_user:read, file_content:read, file_metadata:read and library_content:read "
                    + "(file_variables:read too on Figma Enterprise). It reaches the files its owner can see.</p>");
        }
        b.append("<form method=\"post\" action=\"").append(base).append("/connections\">").append(Html.csrf(s))
                .append("<input type=\"hidden\" name=\"action\" value=\"figma-save\">")
                .append("<label>Personal access token <input type=\"password\" name=\"figma_token\" autocomplete=\"off\" "
                        + "maxlength=\"512\" required></label> <button>")
                .append(c.isPresent() ? "Replace token" : "Connect Figma").append("</button></form>");
        if (c.isPresent()) {
            b.append("<form method=\"post\" action=\"").append(base).append("/connections\">").append(Html.csrf(s))
                    .append("<input type=\"hidden\" name=\"action\" value=\"figma-remove\"><button>Remove</button></form>");
        }
        b.append("<p class=\"note\">Agents borrow Figma through Zer0, never with their own keys: enable an agent link to "
                + "<b>figma</b> on <a href=\"").append(base).append("/agent-links\">Agent links</a> with figma:read. "
                + "Zer0 checks the token with Figma when you save it and again at most every 10 minutes while lending "
                + "it; agents ask again every hour.</p>");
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
        if (figma != null && figma.configured() && "figma-save".equals(action)) {
            return back(tenant, switch (figma.save(tenant, form.getFirst("figma_token"), session.get().user().id())) {
                case DONE -> "figma-connected";
                case EMPTY -> "figma-empty";
                case REJECTED -> "figma-rejected";
                case UNREACHABLE -> "figma-error";
            });
        }
        if (figma != null && "figma-remove".equals(action)) {
            figma.disconnect(tenant, session.get().user().id());
            return back(tenant, "figma-removed");
        }
        if (trello != null && "trello-connect".equals(action)) {
            try {
                trello.connect(tenant, form.getFirst("trello_key"), form.getFirst("trello_token"),
                        session.get().user().id());
                return back(tenant, "trello-connected");
            } catch (com.zer0.connections.TrelloConnections.ConnectRefused e) {
                return render(tenant, session.get(), null, e.getMessage(), HttpStatus.BAD_REQUEST);
            }
        }
        if (trello != null && "trello-disconnect".equals(action)) {
            trello.disconnect(tenant, session.get().user().id());
            return back(tenant, "trello-disconnected");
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
