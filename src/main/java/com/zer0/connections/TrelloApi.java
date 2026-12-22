package com.zer0.connections;

import java.time.Instant;
import java.util.Optional;

/**
 * Trello's REST API as far as Zer0 needs it (SMA-219): check that an API key and token work, and when the token
 * expires. The key and token travel in the {@code Authorization} header, never in logs or exception messages.
 */
public interface TrelloApi {

    /** The Trello account the token belongs to. */
    record Member(String id, String username, String fullName) {}

    /**
     * Trello refused the key or token (HTTP 4xx other than 429). {@code reason} is Trello's own short text (e.g.
     * {@code invalid key}), sanitized and never containing the key or token; {@code status} is the HTTP status.
     */
    final class Refused extends RuntimeException {
        public final int status;
        public final String reason;

        public Refused(int status, String reason) {
            super("Trello refused (" + reason + ")", null, false, false);
            this.status = status;
            this.reason = reason;
        }
    }

    /** Trello could not be reached, timed out, rate-limited or failed (5xx). Safe to show. */
    final class Unavailable extends RuntimeException {
        public Unavailable(String message) {
            super(message, null, false, false);
        }
    }

    /** {@code GET /1/members/me}: who the token is. */
    Member me(String key, String token);

    /** {@code GET /1/tokens/{token}}: when the token expires; empty = never. */
    Optional<Instant> tokenExpiry(String key, String token);
}
