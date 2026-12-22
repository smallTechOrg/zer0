package com.zer0.web;

import com.zer0.identity.Directory;
import com.zer0.identity.GoogleSignIn;
import com.zer0.identity.Roles;
import com.zer0.identity.Secrets;
import com.zer0.identity.SignInService;
import com.zer0.identity.WebSessions;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Signing in to Zer0 itself with Google: {@code /login} starts it (state, nonce and PKCE, bound to the browser),
 * {@code /auth/google/callback} finishes it and starts Zer0's session, {@code /logout} ends it ("sign out
 * everywhere" for Zer0; each agent keeps its own session).
 */
@RestController
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final GoogleSignIn google;
    private final SignInService signIn;
    private final WebSessions sessions;
    private final Directory directory;
    private final GoogleConnectController connect;

    public AuthController(GoogleSignIn google, SignInService signIn, WebSessions sessions, Directory directory,
            GoogleConnectController connect) {
        this.connect = connect;
        this.google = google;
        this.signIn = signIn;
        this.sessions = sessions;
        this.directory = directory;
    }

    // "/" (home) is in StaticSiteController: the website for visitors, /me for someone signed in.

    @GetMapping("/login")
    public ResponseEntity<String> login(@RequestParam(name = "return_to", required = false) String returnTo,
            @RequestParam(name = "prompt", required = false) String prompt,
            HttpServletRequest request, HttpServletResponse response) {
        String target = WebSessions.safeReturnTo(returnTo);
        // prompt=select_account (or login): always ask Google which account, even with a Zer0 session. The old
        // session stays until the callback succeeds; then it is replaced by the new person's session.
        boolean askGoogle = "select_account".equals(prompt) || "login".equals(prompt);
        if (!askGoogle && sessions.current(request).isPresent()) {
            return Html.redirect(target);
        }
        if (!google.configured()) {
            return Html.page(HttpStatus.SERVICE_UNAVAILABLE, "Sign-in is not set up",
                    "<p>Zer0 has no Google sign-in configured yet (ZER0_GOOGLE_CLIENT_ID and ZER0_GOOGLE_CLIENT_SECRET).</p>");
        }
        String state = Secrets.token(32);
        String nonce = Secrets.token(32);
        String verifier = Secrets.token(48);
        sessions.startLogin(response, state, new WebSessions.LoginState(nonce, verifier, target));
        return Html.redirect(google.authorizationUrl(state, nonce, Secrets.s256(verifier)));
    }

    @GetMapping(GoogleSignIn.CALLBACK_PATH)
    public ResponseEntity<String> callback(@RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request, HttpServletResponse response) {
        Optional<WebSessions.LoginState> login = sessions.finishLogin(request, response, state);
        if (login.isEmpty()) {
            return failed(HttpStatus.BAD_REQUEST, "This sign-in link is not valid any more. Please start again.");
        }
        if (login.get().purpose() != null && login.get().purpose().startsWith(GoogleConnectController.PURPOSE)) {
            // SMA-190: back from connecting Google for agents, not a sign-in.
            return connect.finish(login.get(), code, error, request);
        }
        if (error != null || code == null || code.isBlank()) {
            return failed(HttpStatus.BAD_REQUEST, "Google sign-in was cancelled or refused.");
        }
        Directory.AppUser user;
        try {
            user = signIn.signIn(google.exchange(code, login.get().codeVerifier(), login.get().nonce()));
        } catch (GoogleSignIn.GoogleException | SignInService.SignInRefused e) {
            log.info("Sign-in failed: {}", e.getMessage());
            return failed(HttpStatus.FORBIDDEN, e.getMessage());
        }
        sessions.create(request, response, user.id());
        return Html.redirect(WebSessions.safeReturnTo(login.get().returnTo()));
    }

    private static ResponseEntity<String> failed(HttpStatus status, String message) {
        return Html.page(status, "Sign-in failed", "<p class=\"err\">" + Html.e(message) + "</p>"
                + "<p><a href=\"/login\">Try again</a></p>");
    }

    @GetMapping("/logout")
    public ResponseEntity<String> logoutPage(HttpServletRequest request) {
        var session = sessions.current(request);
        if (session.isEmpty()) {
            return Html.page(HttpStatus.OK, "Signed out", "<p>You are not signed in to Zer0.</p>"
                    + "<p><a href=\"/login\">Sign in with Google</a></p>");
        }
        boolean admin = directory.memberships(session.get().user().id()).stream()
                .anyMatch(m -> Roles.manages(m.tenantRole()));
        return Html.page(HttpStatus.OK, "Sign out", "<p>Signed in as " + Html.e(session.get().user().email())
                + ". Signing out of Zer0 does not end the sessions each agent keeps, but it stops agents from calling "
                + "other agents for you until you sign in to them again.</p>"
                + "<form method=\"post\" action=\"/logout\">" + Html.csrf(session.get())
                + "<button type=\"submit\">Sign out of Zer0</button></form>", Html.nav(admin));
    }

    @PostMapping("/logout")
    public ResponseEntity<String> logout(@RequestParam(name = WebSessions.CSRF_FIELD, required = false) String csrf,
            HttpServletRequest request, HttpServletResponse response) {
        var session = sessions.current(request);
        if (session.isPresent() && !WebSessions.csrfValid(session.get(), csrf)) {
            return Html.page(HttpStatus.FORBIDDEN, "Not signed out", "<p class=\"err\">The form expired. "
                    + "<a href=\"/logout\">Try again</a>.</p>");
        }
        session.ifPresent(s -> signIn.signOutEverywhere(s.user().id()));
        sessions.destroy(request, response);
        return Html.page(HttpStatus.OK, "Signed out", "<p>You are signed out of Zer0.</p>"
                + "<p><a href=\"/login\">Sign in again</a></p>");
    }
}
