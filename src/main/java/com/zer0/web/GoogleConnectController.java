package com.zer0.web;

import com.zer0.connections.GoogleConnections;
import com.zer0.connections.GoogleLending;
import com.zer0.identity.AgentLinks;
import com.zer0.identity.Directory;
import com.zer0.identity.GoogleSignIn;
import com.zer0.identity.Secrets;
import com.zer0.identity.WebSessions;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * SMA-190: a person connects their Google account for agents, per organisation, from /me. Zer0 asks Google for the
 * scopes the organisation's enabled agent links to {@code google} use (all of them at once, plus any granted before),
 * keeps the refresh token encrypted, and lends short-lived access tokens through the token exchange. The Google
 * account must be the one the person signs in to Zer0 with. Disconnecting removes the row and revokes it at Google.
 */
@RestController
public class GoogleConnectController {

    private static final Logger log = LoggerFactory.getLogger(GoogleConnectController.class);
    static final String PURPOSE = "google_connect:";

    private final WebAuth auth;
    private final Directory directory;
    private final AgentLinks links;
    private final GoogleConnections connections;
    private final GoogleSignIn google;
    private final WebSessions sessions;

    public GoogleConnectController(WebAuth auth, Directory directory, AgentLinks links, GoogleConnections connections,
            GoogleSignIn google, WebSessions sessions) {
        this.auth = auth;
        this.directory = directory;
        this.links = links;
        this.connections = connections;
        this.google = google;
        this.sessions = sessions;
    }

    /** The Zer0 scopes the tenant's enabled links to google use. */
    public List<String> wanted(String tenant) {
        Set<String> out = new LinkedHashSet<>();
        links.all(tenant).stream().filter(l -> GoogleLending.TARGET.equals(l.target()) && l.enabled())
                .forEach(l -> out.addAll(l.scopes()));
        return GoogleLending.SCOPES.stream().filter(out::contains).toList();
    }

    /**
     * A link, not a form: the page's CSP allows forms to post only to this site, and this goes on to Google. Starting
     * it only shows Google's consent screen, which the person must accept themselves.
     */
    @GetMapping("/me/google/connect")
    public ResponseEntity<String> start(@RequestParam("tenant") String tenant, HttpServletRequest request,
            HttpServletResponse response) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return Html.redirect(WebAuth.loginFor(request));
        }
        Directory.AppUser user = session.get().user();
        if (directory.tenantRole(tenant, user.id()).isEmpty()) {
            return Html.page(HttpStatus.FORBIDDEN, "Not connected", "<p class=\"err\">You are not a member of "
                    + Html.e(tenant) + ".</p><p><a href=\"/me\">Back</a></p>");
        }
        if (!connections.configured()) {
            return Html.page(HttpStatus.SERVICE_UNAVAILABLE, "Not available", "<p>Google connections are not set up "
                    + "in Zer0 yet.</p><p><a href=\"/me\">Back</a></p>");
        }
        List<String> scopes = wanted(tenant);
        if (scopes.isEmpty()) {
            return Html.page(HttpStatus.OK, "Nothing to connect", "<p>No agent in " + Html.e(tenant) + " uses Google "
                    + "through Zer0 yet, so there is nothing to connect.</p><p><a href=\"/me\">Back</a></p>");
        }
        String state = Secrets.token(32);
        String nonce = Secrets.token(32);
        String verifier = Secrets.token(48);
        sessions.startLogin(response, state, new WebSessions.LoginState(nonce, verifier, "/me", PURPOSE + tenant));
        return Html.redirect(google.connectUrl(state, nonce, Secrets.s256(verifier),
                GoogleLending.googleScopes(scopes), user.email()));
    }

    /** Back from Google (through the sign-in callback, whose address Google knows). */
    ResponseEntity<String> finish(WebSessions.LoginState login, String code, String error,
            HttpServletRequest request) {
        String tenant = login.purpose().substring(PURPOSE.length());
        var session = auth.session(request);
        if (session.isEmpty()) {
            return failed(HttpStatus.FORBIDDEN, "Your Zer0 session ended. Sign in and connect again.");
        }
        Directory.AppUser user = session.get().user();
        if (error != null || code == null || code.isBlank()) {
            return failed(HttpStatus.BAD_REQUEST, "Google was not connected: it was cancelled or refused.");
        }
        if (directory.tenantRole(tenant, user.id()).isEmpty()) {
            return failed(HttpStatus.FORBIDDEN, "You are not a member of " + tenant + ".");
        }
        GoogleSignIn.Connected c;
        try {
            c = google.exchangeConnection(code, login.codeVerifier(), login.nonce());
        } catch (GoogleSignIn.GoogleException e) {
            log.info("google_connection tenant={} user={} action=connect_failed reason={}", tenant, user.id(),
                    e.getMessage());
            return failed(HttpStatus.BAD_GATEWAY, e.getMessage());
        }
        boolean same = (user.googleSub() != null && user.googleSub().equals(c.identity().sub()))
                || (user.email() != null && user.email().toLowerCase(Locale.ROOT)
                        .equals(c.identity().email().toLowerCase(Locale.ROOT)));
        if (!same) {
            google.revoke(c.refreshToken());
            log.info("google_connection tenant={} user={} action=connect_refused reason=other_account", tenant,
                    user.id());
            return failed(HttpStatus.FORBIDDEN, "That Google account (" + c.identity().email() + ") is not the one "
                    + "you sign in to Zer0 with (" + user.email() + "). Connect " + user.email() + ".");
        }
        connections.save(tenant, user.id(), c);
        return Html.redirect("/me#google");
    }

    @PostMapping("/me/google/disconnect")
    public ResponseEntity<String> disconnect(@RequestParam(name = "tenant", required = false) String tenant,
            @RequestParam(name = WebSessions.CSRF_FIELD, required = false) String csrf, HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return Html.redirect(WebAuth.loginFor(request));
        }
        if (!WebSessions.csrfValid(session.get(), csrf)) {
            return failed(HttpStatus.FORBIDDEN, "The form expired. Go back and try again.");
        }
        if (tenant != null) {
            connections.disconnect(tenant, session.get().user().id(), "person");
        }
        return Html.redirect("/me#google");
    }

    private static ResponseEntity<String> failed(HttpStatus status, String message) {
        return Html.page(status, "Google not connected", "<p class=\"err\">" + Html.e(message) + "</p>"
                + "<p><a href=\"/me\">Back to My access</a></p>");
    }
}
