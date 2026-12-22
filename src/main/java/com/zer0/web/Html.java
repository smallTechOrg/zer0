package com.zer0.web;

import com.zer0.identity.WebSessions;
import java.net.URI;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** Minimal server-rendered pages. Every dynamic value goes through {@link #e}. */
public final class Html {

    static final String CSP = "default-src 'none'; style-src 'unsafe-inline'; img-src https: data:; "
            + "form-action 'self'; frame-ancestors 'none'; base-uri 'none'";

    private static final String STYLE = """
            body{font-family:system-ui,-apple-system,sans-serif;max-width:60rem;margin:2rem auto;padding:0 1rem;\
            color:#111827;line-height:1.45}h1{font-size:1.5rem}h2{font-size:1.15rem;margin-top:2rem}\
            table{border-collapse:collapse;margin:.5rem 0}td,th{border:1px solid #d1d5db;padding:.3rem .5rem;\
            text-align:left;vertical-align:top}th{background:#f3f4f6}nav a{margin-right:1rem}\
            .note{color:#4b5563}.secret{font-family:monospace;background:#fef3c7;padding:.5rem;display:inline-block}\
            .err{color:#b91c1c}button,input,select{font:inherit}form.inline{display:inline}""";

    private Html() {}

    /** Escapes text for HTML element content and quoted attribute values. */
    public static String e(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (char c : s.toCharArray()) {
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    /** The hidden CSRF field for a form of this session. */
    public static String csrf(WebSessions.Session session) {
        return "<input type=\"hidden\" name=\"" + WebSessions.CSRF_FIELD + "\" value=\"" + e(session.csrf()) + "\">";
    }

    public static ResponseEntity<String> page(HttpStatus status, String title, String body) {
        return page(status, title, body, null);
    }

    /** A full page. {@code nav} (already HTML) is shown on top when given. */
    public static ResponseEntity<String> page(HttpStatus status, String title, String body, String nav) {
        return page(status, title, body, nav, null);
    }

    /**
     * A full page with one inline script (a constant, never built from request data). The CSP allows exactly that
     * script by its SHA-256 hash; everything else stays blocked.
     */
    public static ResponseEntity<String> page(HttpStatus status, String title, String body, String nav, String script) {
        String html = "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + e(title) + " · Zer0</title><style>" + STYLE + "</style></head><body>"
                + (nav == null ? "" : "<nav>" + nav + "</nav>")
                + "<h1>" + e(title) + "</h1>" + body + (script == null ? "" : "<script>" + script + "</script>")
                + "</body></html>";
        String csp = script == null ? CSP : CSP + "; script-src '" + scriptHash(script) + "'";
        return ResponseEntity.status(status).contentType(new MediaType("text", "html", java.nio.charset.StandardCharsets.UTF_8))
                .cacheControl(CacheControl.noStore()).header("Content-Security-Policy", csp).body(html);
    }

    /** The CSP source of an inline script: {@code sha256-<base64>}. */
    static String scriptHash(String script) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(script.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return "sha256-" + java.util.Base64.getEncoder().encodeToString(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static ResponseEntity<String> redirect(String location) {
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(location))
                .cacheControl(CacheControl.noStore()).header(HttpHeaders.CONTENT_TYPE, "text/plain").body("");
    }

    /** The navigation for a signed-in person. */
    public static String nav(boolean admin) {
        return "<a href=\"/me\">My access</a>" + (admin ? "<a href=\"/admin\">Admin</a>" : "")
                + "<a href=\"/logout\">Sign out</a>";
    }
}
