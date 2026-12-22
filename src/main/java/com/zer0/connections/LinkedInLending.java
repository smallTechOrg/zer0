package com.zer0.connections;

import java.time.Duration;
import java.util.List;

/**
 * What an agent may borrow from the tenant's LinkedIn page connection held by Zer0 (spec/identity.md C.7): the scopes
 * offered on agent links to the target {@code linkedin}. {@code linkedin:post} publishes as the page and needs the
 * editor role on the calling agent; {@code linkedin:read} reads the page's posts and statistics and needs viewer. Zer0
 * cannot narrow a LinkedIn token, so the scopes are enforced by the agent link and the role.
 */
public final class LinkedInLending {

    public static final String TARGET = "linkedin";
    public static final String POST = "linkedin:post";
    public static final String READ = "linkedin:read";
    public static final List<String> SCOPES = List.of(POST, READ);
    /** What Zer0 asks LinkedIn for when a page admin connects. */
    public static final String OAUTH_SCOPES = "w_organization_social r_organization_social rw_organization_admin";
    /** The lent token is a lease: expires_in is at most this, so removing the connection or link takes effect. */
    public static final long LEASE_SECONDS = 3600;
    /** Refresh the access token when it has less than this left (and a refresh token is held). */
    public static final Duration REFRESH_WITHIN = Duration.ofDays(1);
    /** The admin page warns this long before the connection ends. */
    public static final Duration WARN_WITHIN = Duration.ofDays(7);

    private LinkedInLending() {}

    public static boolean needsEditor(String scope) {
        return !READ.equals(scope);
    }
}
