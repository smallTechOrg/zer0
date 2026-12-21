package com.zer0.connections;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The scope to GitHub App permission mapping and the editor rule (pure). */
class GitHubLendingTest {

    private static final Map<String, String> READ_SET = Map.of("metadata", "read", "contents", "read", "issues", "read",
            "pull_requests", "read", "checks", "read", "statuses", "read");

    @Test
    void readIsOnlyTheReadSet() {
        assertThat(GitHubLending.permissions(List.of("github:read"))).isEqualTo(READ_SET);
    }

    @Test
    void writeAddsIssuesAndPullRequestsWrite() {
        Map<String, String> p = GitHubLending.permissions(List.of("github:write"));
        assertThat(p).containsEntry("issues", "write").containsEntry("pull_requests", "write")
                .containsEntry("contents", "read").doesNotContainKeys("deployments", "administration");
    }

    @Test
    void codeWriteIsExactlyTheReadSetPlusContentsAndPullRequestsWriteAndDeploymentsRead() {
        assertThat(GitHubLending.permissions(List.of("github:code.write"))).isEqualTo(Map.of("metadata", "read",
                "contents", "write", "issues", "read", "pull_requests", "write", "checks", "read", "statuses", "read",
                "deployments", "read"));
    }

    @Test
    void repoCreateIsTheReadSetPlusAdministrationWrite() {
        Map<String, String> expected = new java.util.HashMap<>(READ_SET);
        expected.put("administration", "write");
        assertThat(GitHubLending.permissions(List.of("github:repo.create"))).isEqualTo(expected);
    }

    @Test
    void allScopesTogetherTakeTheStrongestPermissions() {
        assertThat(GitHubLending.permissions(GitHubLending.SCOPES)).isEqualTo(Map.of("metadata", "read",
                "contents", "write", "issues", "write", "pull_requests", "write", "checks", "read", "statuses", "read",
                "deployments", "read", "administration", "write"));
    }

    @Test
    void noScopeGivesNoPermissionsAndUnknownScopesAreIgnored() {
        assertThat(GitHubLending.permissions(List.of())).isEmpty();
        assertThat(GitHubLending.permissions(List.of("github:admin"))).isEmpty();
    }

    @Test
    void writingScopesNeedTheEditorRoleAndReadDoesNot() {
        assertThat(GitHubLending.needsEditor("github:write")).isTrue();
        assertThat(GitHubLending.needsEditor("github:code.write")).isTrue();
        assertThat(GitHubLending.needsEditor("github:repo.create")).isTrue();
        assertThat(GitHubLending.needsEditor("github:read")).isFalse();
    }

    @Test
    void scopesAreOfferedInTheDocumentedOrder() {
        assertThat(GitHubLending.SCOPES)
                .containsExactly("github:read", "github:write", "github:code.write", "github:repo.create");
    }
}
