package com.zer0.connections;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What an agent may borrow from Zer0's GitHub connection (SMA-202): the scopes offered on agent links to the target
 * {@code github}, and the GitHub App permissions each scope maps to. A token is narrowed to exactly the permissions
 * of the granted scopes.
 *
 * <p>Every scope carries the read set (metadata, contents, issues, pull_requests, checks, statuses: read). On top:
 * {@code github:write} adds issues and pull_requests write; {@code github:code.write} adds contents write,
 * pull_requests write and deployments read (push a branch, open a pull request, see its preview deployment);
 * {@code github:repo.create} adds administration write (create repositories). The GitHub App must hold these
 * permissions (smallTechOrg accepted them; other organisations accept them when GitHub asks). Administration write
 * can also delete repositories, so it is its own scope.
 */
public final class GitHubLending {

    public static final String TARGET = Connections.GITHUB;
    public static final String READ = "github:read";
    public static final String WRITE = "github:write";
    public static final String CODE_WRITE = "github:code.write";
    public static final String REPO_CREATE = "github:repo.create";
    /** In the order the agent links page shows and stores them. */
    public static final List<String> SCOPES = List.of(READ, WRITE, CODE_WRITE, REPO_CREATE);

    private GitHubLending() {}

    /** GitHub App permissions for the granted scopes (every scope includes read). */
    public static Map<String, String> permissions(List<String> scopes) {
        Map<String, String> p = new LinkedHashMap<>();
        if (SCOPES.stream().anyMatch(scopes::contains)) {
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
        if (scopes.contains(CODE_WRITE)) {
            p.put("contents", "write");
            p.put("pull_requests", "write");
            p.put("deployments", "read");
        }
        if (scopes.contains(REPO_CREATE)) {
            p.put("administration", "write");
        }
        return p;
    }

    /** Whether a scope needs the editor role on the calling agent (writes do). */
    public static boolean needsEditor(String scope) {
        return WRITE.equals(scope) || CODE_WRITE.equals(scope) || REPO_CREATE.equals(scope);
    }
}
