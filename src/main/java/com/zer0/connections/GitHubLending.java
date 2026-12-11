package com.zer0.connections;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What an agent may borrow from Zer0's GitHub connection (SMA-202): the scopes offered on agent links to the target
 * {@code github}, and the GitHub App permissions each scope maps to. A token is narrowed to exactly the permissions
 * of the granted scopes.
 */
public final class GitHubLending {

    public static final String TARGET = Connections.GITHUB;
    public static final String READ = "github:read";
    public static final String WRITE = "github:write";
    public static final List<String> SCOPES = List.of(READ, WRITE);

    private GitHubLending() {}

    /** GitHub App permissions for the granted scopes (write includes read). */
    public static Map<String, String> permissions(List<String> scopes) {
        Map<String, String> p = new LinkedHashMap<>();
        if (scopes.contains(READ) || scopes.contains(WRITE)) {
            p.put("metadata", "read");
            p.put("contents", "read");
            p.put("issues", "read");
            p.put("pull_requests", "read");
            p.put("checks", "read");
            p.put("statuses", "read");
        }
        if (scopes.contains(WRITE)) {
            p.put("issues", "write");
            p.put("pull_requests", "write");
        }
        return p;
    }

    /** Whether a scope needs the editor role on the calling agent (writes do). */
    public static boolean needsEditor(String scope) {
        return WRITE.equals(scope);
    }
}
