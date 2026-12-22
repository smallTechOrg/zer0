package com.zer0.connections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zer0.support.FakeGitHub;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** SMA-202: Zer0's GitHub App client against a fake GitHub: key formats, app JWT, installations, narrowed tokens. */
class GitHubAppTest {

    static FakeGitHub github;

    @BeforeAll
    static void start() throws Exception {
        github = new FakeGitHub();
    }

    @AfterAll
    static void stop() {
        github.close();
    }

    GitHubApp app(String pem) {
        return new GitHubApp(new GitHubSettings(FakeGitHub.APP_ID, "zer0-test", pem, FakeGitHub.CLIENT_ID,
                FakeGitHub.CLIENT_SECRET, github.base(), github.base()));
    }

    @Test
    void readsBothKeyFormatsAndEscapedNewlines() {
        assertThat(app(github.privateKeyPem()).installation(FakeGitHub.INSTALLATION)).get()
                .extracting(GitHubApp.Installation::accountLogin).isEqualTo("smallTechOrg");
        assertThat(app(github.privateKeyPkcs8Pem()).installation(FakeGitHub.INSTALLATION)).isPresent();
        assertThat(app(github.privateKeyPem().replace("\n", "\\n")).installation(FakeGitHub.INSTALLATION)).isPresent();
        assertThat(app(github.privateKeyPem()).installation(999L)).isEmpty();
        assertThatThrownBy(() -> app("not a key").installation(FakeGitHub.INSTALLATION))
                .hasMessageContaining("ZER0_GITHUB_APP_KEY");
    }

    @Test
    void tokensAreNarrowedAndCachedPerPermissionSet() {
        GitHubApp a = app(github.privateKeyPem());
        int before = github.tokenRequests.size();
        GitHubApp.Token read = a.installationToken(FakeGitHub.INSTALLATION, GitHubLending.permissions(
                java.util.List.of(GitHubLending.READ)));
        assertThat(a.installationToken(FakeGitHub.INSTALLATION, Map.of("contents", "read", "metadata", "read",
                "issues", "read", "pull_requests", "read", "checks", "read", "statuses", "read"))).isEqualTo(read);
        GitHubApp.Token write = a.installationToken(FakeGitHub.INSTALLATION, GitHubLending.permissions(
                java.util.List.of(GitHubLending.WRITE)));
        assertThat(write.value()).isNotEqualTo(read.value());
        assertThat(github.tokenRequests.size() - before).isEqualTo(2);
        a.forget(FakeGitHub.INSTALLATION);
        a.installationToken(FakeGitHub.INSTALLATION, GitHubLending.permissions(java.util.List.of(GitHubLending.READ)));
        assertThat(github.tokenRequests.size() - before).isEqualTo(3);
    }

    @Test
    void personCheckUsesTheOAuthCodeAndRevokesTheirToken() {
        GitHubApp a = app(github.privateKeyPem());
        int revoked = github.revoked.get();
        assertThat(a.personSeesInstallation("good-code", FakeGitHub.INSTALLATION)).isTrue();
        assertThat(a.personSeesInstallation("good-code", 7L)).isFalse();
        assertThat(github.revoked.get() - revoked).isEqualTo(2);
        assertThat(a.personSeesInstallation("bad-code", FakeGitHub.INSTALLATION)).isFalse();
    }

    @Test
    void installUrlCarriesTheState() {
        assertThat(app(github.privateKeyPem()).installUrl("smalltech.1.abc"))
                .isEqualTo(github.base() + "/apps/zer0-test/installations/new?state=smalltech.1.abc");
    }
}
