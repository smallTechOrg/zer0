package com.zer0.connections;

import java.util.List;

/**
 * What an agent may borrow from the tenant's Figma connection held by Zer0 (spec/identity.md C.6): the one scope
 * offered on agent links to the target {@code figma}. A personal access token cannot be narrowed by Zer0, so
 * {@code figma:read} is enforced by the link and by the read-only token the admin stores; it needs only the viewer
 * role on the calling agent.
 */
public final class FigmaLending {

    public static final String TARGET = "figma";
    public static final String READ = "figma:read";
    public static final List<String> SCOPES = List.of(READ);
    /** The lent token is a lease: agents ask again after this many seconds instead of keeping it. */
    public static final long LEASE_SECONDS = 3600;
    /** The header a personal access token goes in (an OAuth token would use Authorization: Bearer). */
    public static final String HEADER = "X-Figma-Token";

    private FigmaLending() {}
}
