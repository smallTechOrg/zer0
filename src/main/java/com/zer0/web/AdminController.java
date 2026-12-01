package com.zer0.web;

import com.zer0.config.Zer0Properties;
import com.zer0.log.ConversationLog;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only views of the log for the owner: recent turns with their ratings, and rating counts per agent. The
 * answers contain people's questions and Zer0's replies, so every request needs either
 * {@code Authorization: Bearer <ZER0_ADMIN_TOKEN>} (scripts; an empty setting disables this path) or a Zer0
 * sign-in as owner or admin of the default tenant (browsers). Otherwise 401. The token is never logged.
 */
@RestController
public class AdminController {

    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 200;
    static final int MAX_REPLY_CHARS = 4000;
    private static final String BEARER = "Bearer ";

    private final Zer0Properties props;
    private final ConversationLog conversations;
    private final WebAuth auth;

    public AdminController(Zer0Properties props, ConversationLog conversations, WebAuth auth) {
        this.props = props;
        this.conversations = conversations;
        this.auth = auth;
    }

    @GetMapping("/admin/turns")
    public ResponseEntity<?> turns(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String header,
            jakarta.servlet.http.HttpServletRequest request,
            @RequestParam(name = "limit", required = false) String limit,
            @RequestParam(name = "rating", required = false) String rating,
            @RequestParam(name = "since", required = false) String since) {
        if (!authorized(header) && !signedInAdmin(request)) {
            return unauthorized();
        }
        int max = DEFAULT_LIMIT;
        if (limit != null && !limit.isBlank()) {
            try {
                max = Math.clamp(Long.parseLong(limit.strip()), 1, MAX_LIMIT);
            } catch (NumberFormatException e) {
                return badRequest("limit must be a number (1-" + MAX_LIMIT + ")");
            }
        }
        String wanted = rating == null || rating.isBlank() ? null : rating.strip().toLowerCase();
        if (wanted != null && !wanted.equals("up") && !wanted.equals("down") && !wanted.equals("none")) {
            return badRequest("rating must be up, down or none");
        }
        OffsetDateTime from = null;
        if (since != null && !since.isBlank()) {
            try {
                from = parseSince(since.strip());
            } catch (DateTimeParseException e) {
                return badRequest("since must be an ISO date (2026-12-01) or date-time (2026-12-01T09:00:00Z)");
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("turns", conversations.recentTurns(max, wanted, from, MAX_REPLY_CHARS));
        return ok(out);
    }

    @GetMapping("/admin/feedback/summary")
    public ResponseEntity<?> feedbackSummary(
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String header,
            jakarta.servlet.http.HttpServletRequest request) {
        if (!authorized(header) && !signedInAdmin(request)) {
            return unauthorized();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("last7Days", conversations.feedbackSummary(7));
        out.put("last30Days", conversations.feedbackSummary(30));
        return ok(out);
    }

    /** A date means the start of that day in UTC. */
    private static OffsetDateTime parseSince(String since) {
        if (since.length() <= 10) {
            return LocalDate.parse(since).atStartOfDay().atOffset(ZoneOffset.UTC);
        }
        return OffsetDateTime.parse(since);
    }

    /** A browser signed in to Zer0 as an owner or admin of the default tenant (the workspace whose turns these are). */
    private boolean signedInAdmin(jakarta.servlet.http.HttpServletRequest request) {
        return auth.session(request).map(s -> auth.managesTenant(s, auth.defaultTenant())).orElse(false);
    }

    /** True only when a token is configured and the request carries exactly it. */
    private boolean authorized(String header) {
        if (!props.adminEnabled() || header == null || !header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            return false;
        }
        // Compare digests: equal length whatever was sent, so timing shows neither content nor length.
        return MessageDigest.isEqual(sha256(props.adminToken().strip()), sha256(header.substring(BEARER.length()).strip()));
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available");
        }
    }

    private static ResponseEntity<?> ok(Object body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<?> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .cacheControl(CacheControl.noStore()).body(Map.of("error", "unauthorized"));
    }

    private static ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("error", message));
    }
}
