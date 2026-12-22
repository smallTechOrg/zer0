package com.zer0.identity;

import com.zer0.identity.Directory.AppUser;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Zer0's own browser sessions: a random cookie value ({@code __Host-zer0_session}: Secure, HttpOnly,
 * SameSite=Lax), of which only a SHA-256 is stored, with a per-session CSRF token for every form. Also the short
 * state of a Google sign-in in progress, bound to the browser that started it by a second cookie.
 */
@Component
public class WebSessions {

    public static final String COOKIE = "__Host-zer0_session";
    public static final String LOGIN_COOKIE = "__Host-zer0_login";
    public static final String CSRF_FIELD = "_csrf";
    static final Duration LIFETIME = Duration.ofDays(7);
    static final Duration LOGIN_LIFETIME = Duration.ofMinutes(10);
    private static final String ATTRIBUTE = WebSessions.class.getName();

    public record Session(AppUser user, String csrf) {}

    /** A Google sign-in in progress. */
    /** A Google round trip in progress. {@code purpose}: null for a sign-in, {@code google_connect:<tenant>} (SMA-190). */
    public record LoginState(String nonce, String codeVerifier, String returnTo, String purpose) {

        public LoginState(String nonce, String codeVerifier, String returnTo) {
            this(nonce, codeVerifier, returnTo, null);
        }
    }

    private final JdbcClient jdbc;
    private final Directory directory;

    public WebSessions(JdbcClient jdbc, Directory directory) {
        this.jdbc = jdbc;
        this.directory = directory;
    }

    /** The signed-in person for this request, if any. */
    public Optional<Session> current(HttpServletRequest request) {
        Object cached = request.getAttribute(ATTRIBUTE);
        if (cached instanceof Session s) {
            return Optional.of(s);
        }
        String value = cookie(request, COOKIE);
        if (value == null || value.length() > 200) {
            return Optional.empty();
        }
        Optional<Session> session = jdbc.sql("SELECT user_id, csrf FROM web_session WHERE id_hash = ? AND expires_at > now()")
                .param(Secrets.sha256(value))
                .query((rs, i) -> new String[] {rs.getString(1), rs.getString(2)}).optional()
                .flatMap(row -> directory.user(row[0]).map(u -> new Session(u, row[1])));
        session.ifPresent(s -> request.setAttribute(ATTRIBUTE, s));
        return session;
    }

    /** Starts a new session for this person, ending the one the browser had (no session fixation). */
    public void create(HttpServletRequest request, HttpServletResponse response, String userId) {
        String old = cookie(request, COOKIE);
        if (old != null) {
            jdbc.sql("DELETE FROM web_session WHERE id_hash = ?").param(Secrets.sha256(old)).update();
        }
        request.removeAttribute(ATTRIBUTE);
        String value = Secrets.token(32);
        jdbc.sql("DELETE FROM web_session WHERE expires_at < now()").update();
        jdbc.sql("INSERT INTO web_session (id_hash, user_id, csrf, expires_at) VALUES (?, ?, ?, ?)")
                .param(Secrets.sha256(value)).param(userId).param(Secrets.token(24))
                .param(OffsetDateTime.now().plus(LIFETIME)).update();
        setCookie(response, COOKIE, value, LIFETIME);
    }

    public void destroy(HttpServletRequest request, HttpServletResponse response) {
        String value = cookie(request, COOKIE);
        if (value != null) {
            jdbc.sql("DELETE FROM web_session WHERE id_hash = ?").param(Secrets.sha256(value)).update();
        }
        request.removeAttribute(ATTRIBUTE);
        setCookie(response, COOKIE, "", Duration.ZERO);
    }

    /** True when the form's token is this session's CSRF token (constant time). */
    public static boolean csrfValid(Session session, String token) {
        return session != null && token != null && Secrets.equal(session.csrf(), token);
    }

    // ---- Google sign-in in progress ----

    /** Records a sign-in in progress and binds it to this browser. */
    public void startLogin(HttpServletResponse response, String state, LoginState login) {
        String browser = Secrets.token(24);
        jdbc.sql("DELETE FROM login_state WHERE expires_at < now()").update();
        jdbc.sql("""
                INSERT INTO login_state (state_hash, browser_hash, nonce, code_verifier, return_to, expires_at, purpose)
                VALUES (?, ?, ?, ?, ?, ?, ?)""")
                .param(Secrets.sha256(state)).param(Secrets.sha256(browser)).param(login.nonce())
                .param(login.codeVerifier()).param(login.returnTo()).param(OffsetDateTime.now().plus(LOGIN_LIFETIME))
                .param(login.purpose())
                .update();
        setCookie(response, LOGIN_COOKIE, browser, LOGIN_LIFETIME);
    }

    /**
     * Takes (once) the sign-in that this state belongs to, only when it has not expired and this browser started it.
     */
    public Optional<LoginState> finishLogin(HttpServletRequest request, HttpServletResponse response, String state) {
        setCookie(response, LOGIN_COOKIE, "", Duration.ZERO);
        String browser = cookie(request, LOGIN_COOKIE);
        if (state == null || state.length() > 200) {
            return Optional.empty();
        }
        var row = jdbc.sql("""
                DELETE FROM login_state WHERE state_hash = ?
                RETURNING browser_hash, nonce, code_verifier, return_to, purpose, expires_at > now() AS live""")
                .param(Secrets.sha256(state)).query().listOfRows();
        if (row.isEmpty() || browser == null) {
            return Optional.empty();
        }
        var r = row.get(0);
        boolean sameBrowser = java.security.MessageDigest.isEqual((byte[]) r.get("browser_hash"), Secrets.sha256(browser));
        if (!sameBrowser || !Boolean.TRUE.equals(r.get("live"))) {
            return Optional.empty();
        }
        return Optional.of(new LoginState((String) r.get("nonce"), (String) r.get("code_verifier"),
                (String) r.get("return_to"), (String) r.get("purpose")));
    }

    // ---- helpers ----

    static String cookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if (name.equals(c.getName()) && c.getValue() != null && !c.getValue().isEmpty()) {
                return c.getValue();
            }
        }
        return null;
    }

    private static void setCookie(HttpServletResponse response, String name, String value, Duration maxAge) {
        ResponseCookie cookie = ResponseCookie.from(name, value).secure(true).httpOnly(true).sameSite("Lax").path("/")
                .maxAge(maxAge).build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    /**
     * A same-site path to go back to after signing in, or {@code /me}. Only a path on Zer0 itself is accepted, so
     * the parameter can never send anyone to another site.
     */
    public static String safeReturnTo(String returnTo) {
        if (returnTo == null || returnTo.isEmpty() || returnTo.length() > 4000 || !returnTo.startsWith("/")
                || returnTo.startsWith("//") || returnTo.startsWith("/\\") || returnTo.chars().anyMatch(c -> c < 0x20 || c == '\\')) {
            return "/me";
        }
        return returnTo;
    }
}
