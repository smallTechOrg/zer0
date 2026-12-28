package com.zer0.connections;

import java.util.List;

/**
 * What an agent may borrow from the tenant's Trello connection (SMA-219): the scopes offered on agent links to the
 * target {@code trello}. A Trello token cannot be narrowed, so the same key and token are lent for both scopes:
 * {@code trello:read} vs {@code trello:write} is enforced by Zer0's policy (link scopes, editor role for writes) and by
 * the agent, not by Trello.
 */
public final class TrelloLending {

    public static final String TARGET = Connections.TRELLO;
    public static final String READ = "trello:read";
    public static final String WRITE = "trello:write";
    /** In the order the agent links page shows and stores them. */
    public static final List<String> SCOPES = List.of(READ, WRITE);

    private TrelloLending() {}

    /** Whether a scope needs the editor role on the calling agent (writes do). */
    public static boolean needsEditor(String scope) {
        return WRITE.equals(scope);
    }
}
