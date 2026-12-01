package com.zer0.web;

import com.zer0.identity.WebSessions;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriUtils;

/**
 * Serves the website ({@link StaticSite}) on every GET that no app route takes. {@code /**} is the least specific
 * pattern, so {@code /login}, {@code /me}, {@code /admin/**}, {@code /oauth2/**}, {@code /.well-known/**},
 * {@code /slack/**}, {@code /health} and the rest always win. Unknown paths get the site's 404.html with status 404.
 *
 * <p>Headers: only what GitHub Pages gave the site (nosniff and HSTS, from {@link SecurityHeadersFilter}); no CSP, no
 * X-Frame-Options, no Referrer-Policy ({@link AppHeadersInterceptor} skips this controller). Cache: hashed
 * {@code /_next/static/**} files a year (immutable), pages a minute, other files ten minutes like GitHub Pages.
 */
@RestController
public class StaticSiteController {

    static final CacheControl IMMUTABLE = CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable();
    static final CacheControl PAGE = CacheControl.maxAge(Duration.ofMinutes(1)).cachePublic();
    static final CacheControl ASSET = CacheControl.maxAge(Duration.ofMinutes(10)).cachePublic();

    private final StaticSite site;
    private final WebSessions sessions;

    public StaticSiteController(StaticSite site, WebSessions sessions) {
        this.site = site;
        this.sessions = sessions;
    }

    /**
     * Zer0's home: someone signed in goes to {@code /me} (as before the site moved here); everyone else gets the
     * website's home page, or, when the app runs without the site, the short sign-in page.
     */
    @GetMapping("/")
    public ResponseEntity<?> home(HttpServletRequest request) {
        if (sessions.current(request).isPresent()) {
            return Html.redirect("/me");
        }
        if (!site.present()) {
            return Html.page(HttpStatus.OK, "Zer0", "<p>smallTech's assistant and sign-in for the Zer0 agents.</p>"
                    + "<p><a href=\"/login\">Sign in with Google</a></p>");
        }
        return serve("/");
    }

    @GetMapping("/**")
    public ResponseEntity<?> page(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return serve(UriUtils.decode(path, StandardCharsets.UTF_8));
    }

    ResponseEntity<?> serve(String urlPath) {
        return switch (site.resolve(urlPath)) {
            case StaticSite.File f -> file(HttpStatus.OK, f, cache(f.path()));
            case StaticSite.Redirect r -> ResponseEntity.status(HttpStatus.MOVED_PERMANENTLY)
                    .header("Location", r.location()).cacheControl(ASSET).build();
            case StaticSite.NotFound n -> notFound();
        };
    }

    private ResponseEntity<?> notFound() {
        return site.file("404.html")
                .<ResponseEntity<?>>map(f -> file(HttpStatus.NOT_FOUND, f, CacheControl.noCache()))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noCache())
                        .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8)).body("Not found\n"));
    }

    private static ResponseEntity<Resource> file(HttpStatus status, StaticSite.File f, CacheControl cache) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(status).contentType(mediaType(f.path())).cacheControl(cache);
        if (status == HttpStatus.OK) {
            try {
                b.lastModified(f.resource().lastModified()); // lets Spring answer If-Modified-Since with 304
            } catch (IOException e) {
                // no Last-Modified then
            }
        }
        return b.body(f.resource());
    }

    static CacheControl cache(String path) {
        if (path.startsWith("_next/static/")) {
            return IMMUTABLE;
        }
        return path.endsWith(".html") || path.endsWith(".txt") ? PAGE : ASSET;
    }

    static MediaType mediaType(String path) {
        MediaType type = MediaTypeFactory.getMediaType(path).orElse(MediaType.APPLICATION_OCTET_STREAM);
        boolean text = type.getType().equals("text") || type.getSubtype().equals("javascript")
                || type.getSubtype().equals("json");
        return text && type.getCharset() == null ? new MediaType(type, StandardCharsets.UTF_8) : type;
    }
}
