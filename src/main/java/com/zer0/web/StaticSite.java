package com.zer0.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

/**
 * The zer0.smalltech.in website: the static Next.js export of {@code web/code} (the zer0-frontend-web submodule;
 * spec/architecture.md, Website). The Docker build puts it in the jar under {@code classpath:/site/}; locally it is
 * usually absent (the app then runs without the pages) or pointed at {@code file:web/code/out/} with
 * {@code ZER0_SITE_LOCATION}.
 *
 * <p>The files are listed once at start, so a request can only ever reach a file of that list (no path tricks).
 * {@link #resolve} maps a URL path to a file the way GitHub Pages serves a Next export.
 */
@Component
public class StaticSite {

    private static final Logger log = LoggerFactory.getLogger(StaticSite.class);

    /** What a URL path resolves to: a file to serve (200), a redirect (to the path with a slash), or nothing. */
    public sealed interface Match {}

    public record File(String path, Resource resource) implements Match {}

    public record Redirect(String location) implements Match {}

    public record NotFound() implements Match {}

    private final Map<String, Resource> files;

    public StaticSite(@Value("${zer0.site.location:classpath:/site/}") String location) {
        this.files = Collections.unmodifiableMap(index(location));
        if (files.isEmpty()) {
            log.info("website: no files at {} (pages are not served; the app routes work as usual)", location);
        } else {
            log.info("website: {} files from {}", files.size(), location);
        }
    }

    public boolean present() {
        return files.containsKey("index.html");
    }

    /** A file by its exact path inside the site ("index.html", "_next/static/x.js"). */
    public Optional<File> file(String path) {
        Resource r = files.get(path);
        return r == null ? Optional.empty() : Optional.of(new File(path, r));
    }

    /**
     * GitHub Pages rules for a Next export: {@code /} is index.html; {@code /about} is the file "about" if there is one,
     * else about.html, else (a directory with an index) a redirect to {@code /about/}; {@code /about/} is
     * about/index.html, else about.html. {@code urlPath} is the decoded path, starting with "/".
     */
    public Match resolve(String urlPath) {
        if (urlPath == null || !urlPath.startsWith("/") || urlPath.contains("\\") || urlPath.indexOf('\0') >= 0) {
            return new NotFound();
        }
        String p = urlPath.substring(1);
        for (String segment : p.split("/", -1)) {
            if (segment.equals("..") || segment.equals(".")) {
                return new NotFound();
            }
        }
        if (p.isEmpty() || p.endsWith("/")) {
            Optional<File> index = file(p + "index.html");
            if (index.isPresent()) {
                return index.get();
            }
            if (!p.isEmpty()) {
                Optional<File> html = file(p.substring(0, p.length() - 1) + ".html");
                if (html.isPresent()) {
                    return html.get();
                }
            }
            return new NotFound();
        }
        Optional<File> exact = file(p);
        if (exact.isPresent()) {
            return exact.get();
        }
        Optional<File> html = file(p + ".html");
        if (html.isPresent()) {
            return html.get();
        }
        if (files.containsKey(p + "/index.html")) {
            return new Redirect(UriUtils.encodePath(urlPath + "/", StandardCharsets.UTF_8));
        }
        return new NotFound();
    }

    private static Map<String, Resource> index(String location) {
        Map<String, Resource> out = new TreeMap<>();
        if (location == null || location.isBlank()) {
            return out;
        }
        String base = location.endsWith("/") ? location : location + "/";
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        try {
            Resource root = resolver.getResource(base);
            if (!root.exists()) {
                return out;
            }
            String rootUrl = root.getURL().toString();
            if (!rootUrl.endsWith("/")) {
                rootUrl += "/";
            }
            for (Resource r : resolver.getResources(base + "**")) {
                String url = r.getURL().toString();
                if (url.endsWith("/") || !url.startsWith(rootUrl) || !r.isReadable()) {
                    continue; // a directory, or not below the root
                }
                String relative = UriUtils.decode(url.substring(rootUrl.length()), StandardCharsets.UTF_8);
                if (!relative.isEmpty()) {
                    out.put(relative, r);
                }
            }
        } catch (IOException e) {
            log.warn("website: cannot list {}: {}", location, e.toString());
        }
        return out;
    }
}
