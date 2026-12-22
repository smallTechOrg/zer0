package com.zer0.connections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.identity.Directory;
import com.zer0.identity.IdentityTokens;
import com.zer0.identity.OidcClients;
import com.zer0.identity.TokenExchange;
import com.zer0.support.FakeGitHub;
import com.zer0.support.IdentityData;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * SMA-202: a tenant admin connects GitHub (Zer0's GitHub App) on the connections page, and an agent borrows a
 * short-lived, narrowed GitHub token through the token exchange (audience github), with every rule checked per call.
 */
@SpringBootTest(properties = {
        "zer0.identity.oidc-clients=tools0=https://tools0.example/auth/zer0/callback;"
                + "code0=https://code0.example/auth/zer0/callback",
        "zer0.mcp.servers=tools0=http://127.0.0.1:1/mcp",
        "ZER0_OIDC_SECRET_TOOLS0=" + GitHubConnectionTest.TOOLS0_SECRET,
        "ZER0_OIDC_SECRET_CODE0=" + GitHubConnectionTest.CODE0_SECRET})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class GitHubConnectionTest {

    static final String TOOLS0_SECRET = "t0-oidc-secret-1234567890-abcdefghijklmn";
    static final String CODE0_SECRET = "c0-oidc-secret-1234567890-abcdefghijklmn";
    static final FakeGitHub GITHUB = start();

    static FakeGitHub start() {
        try {
            return new FakeGitHub();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry r) {
        r.add("zer0.github.app-id", () -> FakeGitHub.APP_ID);
        r.add("zer0.github.slug", () -> "zer0-test");
        r.add("zer0.github.private-key", GITHUB::privateKeyPem);
        r.add("zer0.github.client-id", () -> FakeGitHub.CLIENT_ID);
        r.add("zer0.github.client-secret", () -> FakeGitHub.CLIENT_SECRET);
        r.add("zer0.github.api-url", GITHUB::base);
        r.add("zer0.github.web-url", GITHUB::base);
    }

    @AfterAll
    static void stop() {
        GITHUB.close();
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    OidcClients clients;

    @Autowired
    IdentityTokens tokens;

    @Autowired
    Directory directory;

    @Autowired
    Connections connections;

    @Autowired
    GitHubApp app;

    String ana;
    Directory.AppUser anaUser;
    String admin;
    IdentityData.Browser adminBrowser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        clients.syncFromEnvironment();
        ana = IdentityData.user(jdbc, "ana@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "tools0", "editor");
        IdentityData.role(jdbc, "smalltech", ana, "code0", "editor");
        anaUser = directory.user(ana).orElseThrow();
        admin = IdentityData.user(jdbc, "admin@smalltech.in");
        IdentityData.member(jdbc, "smalltech", admin, "admin");
        adminBrowser = IdentityData.signIn(jdbc, admin);
        GITHUB.visible.clear();
        GITHUB.visible.add(FakeGitHub.INSTALLATION);
        GITHUB.tokenRequests.clear();
        app.forget(FakeGitHub.INSTALLATION);
    }

    void link(boolean enabled, String scopes) {
        linkFrom("tools0", enabled, scopes);
    }

    void linkFrom(String source, boolean enabled, String scopes) {
        jdbc.sql("DELETE FROM agent_link").update();
        jdbc.sql("INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled) VALUES (?, ?, ?, ?, ?)")
                .param("smalltech").param(source).param("github").param(scopes).param(enabled).update();
    }

    void connected() {
        connections.connect("smalltech", Connections.GITHUB, String.valueOf(FakeGitHub.INSTALLATION), "smallTechOrg",
                admin);
    }

    MockHttpServletResponse borrow(String role, String scope) throws Exception {
        return borrowAs("tools0", TOOLS0_SECRET, role, scope);
    }

    MockHttpServletResponse borrowAs(String client, String secret, String role, String scope) throws Exception {
        String identity = tokens.forAgentCall(client, anaUser, "smalltech", role, "U0SLACK");
        String basic = "Basic " + Base64.getEncoder().encodeToString((client + ":" + secret)
                .getBytes(StandardCharsets.UTF_8));
        return mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", identity).param("subject_token_type", TokenExchange.TYPE_JWT)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", "github")
                .param("scope", scope)).andReturn().getResponse();
    }

    static JsonObject json(MockHttpServletResponse r) throws Exception {
        return JsonParser.parseString(r.getContentAsString()).getAsJsonObject();
    }

    // ---- lending ----

    @Test
    void anEnabledLinkLendsANarrowedReadTokenAndReusesIt(CapturedOutput out) throws Exception {
        connected();
        link(true, "github:read github:write");
        MockHttpServletResponse r = borrow("editor", "github:read");
        assertThat(r.getStatus()).isEqualTo(200);
        JsonObject b = json(r);
        assertThat(b.get("access_token").getAsString()).startsWith("ghs_test");
        assertThat(b.get("issued_token_type").getAsString()).isEqualTo(TokenExchange.TYPE_ACCESS_TOKEN);
        assertThat(b.get("token_type").getAsString()).isEqualTo("Bearer");
        assertThat(b.get("expires_in").getAsLong()).isBetween(3000L, 3600L);
        assertThat(b.get("github_account").getAsString()).isEqualTo("smallTechOrg");
        assertThat(GITHUB.tokenRequests).hasSize(1);
        assertThat(GITHUB.tokenRequests.get(0)).contains("\"contents\":\"read\"").contains("\"issues\":\"read\"")
                .doesNotContain("write");
        // Cached: the same scopes do not mint another token.
        assertThat(json(borrow("editor", "github:read")).get("access_token").getAsString())
                .isEqualTo(b.get("access_token").getAsString());
        assertThat(GITHUB.tokenRequests).hasSize(1);
        assertThat(out.getOut()).contains("token_exchange client=tools0").contains("audience=github")
                .contains("decision=allow reason=github_token").doesNotContain(b.get("access_token").getAsString());
    }

    @Test
    void writeScopeAddsIssueAndPullRequestWriteForEditors() throws Exception {
        connected();
        link(true, "github:read github:write");
        assertThat(borrow("editor", "github:read github:write").getStatus()).isEqualTo(200);
        assertThat(GITHUB.tokenRequests.get(GITHUB.tokenRequests.size() - 1)).contains("\"issues\":\"write\"")
                .contains("\"pull_requests\":\"write\"").contains("\"contents\":\"read\"");
    }

    @Test
    void writeNeedsTheEditorRoleOnTheCallingAgent() throws Exception {
        connected();
        link(true, "github:read github:write");
        jdbc.sql("UPDATE agent_role SET role = 'viewer' WHERE user_id = ? AND agent = 'tools0'").param(ana).update();
        MockHttpServletResponse r = borrow("viewer", "github:write");
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(json(r).get("error").getAsString()).isEqualTo("invalid_scope");
        assertThat(json(r).get("error_description").getAsString()).contains("can only read on GitHub");
        assertThat(borrow("viewer", "github:read").getStatus()).isEqualTo(200);
    }

    @Test
    void refusedWithoutAnEnabledLinkOrAnAllowedScopeOrAConnection() throws Exception {
        link(true, "github:read");
        MockHttpServletResponse notConnected = borrow("editor", "github:read");
        assertThat(json(notConnected).get("error").getAsString()).isEqualTo("invalid_target");
        assertThat(json(notConnected).get("error_description").getAsString())
                .contains("GitHub is not connected for smalltech").contains("/admin/t/smalltech/connections");

        connected();
        MockHttpServletResponse scope = borrow("editor", "github:write");
        assertThat(json(scope).get("error").getAsString()).isEqualTo("invalid_scope");

        link(false, "github:read");
        MockHttpServletResponse disabled = borrow("editor", "github:read");
        assertThat(json(disabled).get("error").getAsString()).isEqualTo("invalid_target");
        assertThat(json(disabled).get("error_description").getAsString())
                .contains("tools0 is not allowed to use GitHub");

        jdbc.sql("DELETE FROM agent_link").update();
        assertThat(json(borrow("editor", "github:read")).get("error").getAsString()).isEqualTo("invalid_target");
        assertThat(GITHUB.tokenRequests).isEmpty();
    }

    @Test
    void githubIsOnlyAnAccessTokenAudience() throws Exception {
        connected();
        link(true, "github:read");
        String identity = tokens.forAgentCall("tools0", anaUser, "smalltech", "editor", "U0SLACK");
        String basic = "Basic " + Base64.getEncoder().encodeToString(("tools0:" + TOOLS0_SECRET)
                .getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse jwtForGithub = mvc.perform(post("/oauth2/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).header("Authorization", basic)
                .param("grant_type", TokenExchange.GRANT_TYPE).param("subject_token", identity)
                .param("subject_token_type", TokenExchange.TYPE_JWT).param("audience", "github")
                .param("scope", "github:read")).andReturn().getResponse();
        assertThat(json(jwtForGithub).get("error").getAsString()).isEqualTo("invalid_request");
        String identity2 = tokens.forAgentCall("tools0", anaUser, "smalltech", "editor", "U0SLACK");
        MockHttpServletResponse accessForAgent = mvc.perform(post("/oauth2/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).header("Authorization", basic)
                .param("grant_type", TokenExchange.GRANT_TYPE).param("subject_token", identity2)
                .param("subject_token_type", TokenExchange.TYPE_JWT)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", "inbox0")
                .param("scope", "inbox0:invoices.read")).andReturn().getResponse();
        assertThat(json(accessForAgent).get("error").getAsString()).isEqualTo("invalid_request");
    }

    @Test
    void theAgentLinksPageOffersGithubAsATarget() throws Exception {
        String html = mvc.perform(get("/admin/t/smalltech/agent-links").cookie(adminBrowser.cookie()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("<option value=\"github\"")
                .contains("github: github:read github:write github:code.write github:repo.create");
    }

    // ---- code0: a registered OIDC client that is not an MCP agent ----

    @Test
    void codeWriteLendsContentsAndPullRequestWriteWithoutAdministration(CapturedOutput out) throws Exception {
        connected();
        linkFrom("code0", true, "github:read github:code.write");
        MockHttpServletResponse r = borrowAs("code0", CODE0_SECRET, "editor", "github:code.write");
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(json(r).get("github_account").getAsString()).isEqualTo("smallTechOrg");
        assertThat(GITHUB.tokenRequests.get(GITHUB.tokenRequests.size() - 1)).contains("\"contents\":\"write\"")
                .contains("\"pull_requests\":\"write\"").contains("\"deployments\":\"read\"")
                .doesNotContain("administration");
        assertThat(out.getOut()).contains("token_exchange client=code0").contains("reason=github_token")
                .doesNotContain(json(r).get("access_token").getAsString());
    }

    @Test
    void codeWriteNeedsTheEditorRoleOnCode0() throws Exception {
        connected();
        linkFrom("code0", true, "github:read github:code.write");
        jdbc.sql("UPDATE agent_role SET role = 'viewer' WHERE user_id = ? AND agent = 'code0'").param(ana).update();
        MockHttpServletResponse r = borrowAs("code0", CODE0_SECRET, "viewer", "github:code.write");
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(json(r).get("error").getAsString()).isEqualTo("invalid_scope");
        assertThat(json(r).get("error_description").getAsString()).contains("can only read on GitHub");
        assertThat(borrowAs("code0", CODE0_SECRET, "viewer", "github:read").getStatus()).isEqualTo(200);
    }

    @Test
    void repoCreateIsASeparateScopeThatAddsAdministrationWrite() throws Exception {
        connected();
        linkFrom("code0", true, "github:read github:code.write");
        MockHttpServletResponse refused = borrowAs("code0", CODE0_SECRET, "editor", "github:repo.create");
        assertThat(refused.getStatus()).isEqualTo(400);
        assertThat(json(refused).get("error").getAsString()).isEqualTo("invalid_scope");
        assertThat(json(refused).get("error_description").getAsString())
                .isEqualTo("Scope github:repo.create is not allowed for code0 → github.");
        assertThat(GITHUB.tokenRequests).isEmpty();

        linkFrom("code0", true, "github:read github:code.write github:repo.create");
        assertThat(borrowAs("code0", CODE0_SECRET, "editor", "github:repo.create").getStatus()).isEqualTo(200);
        assertThat(GITHUB.tokenRequests.get(GITHUB.tokenRequests.size() - 1)).contains("\"administration\":\"write\"");
    }

    String addLink(String source, String target) throws Exception {
        return mvc.perform(post("/admin/t/smalltech/agent-links").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .cookie(adminBrowser.cookie()).param("_csrf", adminBrowser.csrf()).param("action", "add")
                .param("source", source).param("target", target)).andReturn().getResponse().getHeader("Location");
    }

    @Test
    void anyOidcClientCanBeTheSourceOfAConnectionLinkButNotOfAnAgentLink() throws Exception {
        String html = mvc.perform(get("/admin/t/smalltech/agent-links").cookie(adminBrowser.cookie()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("<option value=\"code0\"").contains("<option value=\"tools0\"");
        jdbc.sql("DELETE FROM agent_link").update();
        assertThat(addLink("code0", "github")).isEqualTo("/admin/t/smalltech/agent-links?msg=added");
        assertThat(addLink("code0", "tools0")).isEqualTo("/admin/t/smalltech/agent-links?msg=unknown-agent");
        assertThat(addLink("signin0", "github")).isEqualTo("/admin/t/smalltech/agent-links?msg=unknown-agent");
        assertThat(jdbc.sql("SELECT count(*) FROM agent_link").query(Integer.class).single()).isEqualTo(1);
    }

    // ---- connecting ----

    String pageHtml() throws Exception {
        return mvc.perform(get("/admin/t/smalltech/connections").cookie(adminBrowser.cookie()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    String stateFromPage() throws Exception {
        String html = pageHtml();
        int i = html.indexOf("/installations/new?state=");
        assertThat(i).isPositive();
        String rest = html.substring(i + "/installations/new?state=".length());
        return java.net.URLDecoder.decode(rest.substring(0, rest.indexOf('"')), StandardCharsets.UTF_8);
    }

    String callback(IdentityData.Browser b, String installation, String code, String state) throws Exception {
        var req = get("/admin/connections/github/callback").cookie(b.cookie());
        if (installation != null) {
            req.param("installation_id", installation);
        }
        if (code != null) {
            req.param("code", code);
        }
        if (state != null) {
            req.param("state", state);
        }
        MockHttpServletResponse r = mvc.perform(req).andReturn().getResponse();
        return r.getStatus() + " " + r.getHeader("Location");
    }

    @Test
    void anAdminConnectsGithubThroughTheInstallRoundTrip(CapturedOutput out) throws Exception {
        assertThat(pageHtml()).contains("Not connected").contains("Connect GitHub");
        String state = stateFromPage();
        assertThat(callback(adminBrowser, "4242", "good-code", state))
                .isEqualTo("303 /admin/t/smalltech/connections?msg=connected");
        assertThat(connections.find("smalltech", Connections.GITHUB)).get()
                .extracting(Connections.Connection::accountLogin).isEqualTo("smallTechOrg");
        assertThat(GITHUB.revoked.get()).isPositive();
        assertThat(pageHtml()).contains("Connected to <b>smallTechOrg</b>").contains("admin@smalltech.in");
        assertThat(out.getOut()).contains("connection_change tenant=smalltech provider=github before=none "
                + "after=github:4242@smallTechOrg");

        var disconnect = post("/admin/t/smalltech/connections").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .cookie(adminBrowser.cookie()).param("_csrf", adminBrowser.csrf()).param("action", "disconnect");
        assertThat(mvc.perform(disconnect).andReturn().getResponse().getHeader("Location"))
                .isEqualTo("/admin/t/smalltech/connections?msg=disconnected");
        assertThat(connections.find("smalltech", Connections.GITHUB)).isEmpty();
    }

    @Test
    void theCallbackRefusesForgedStatesUnseenInstallationsAndOtherBrowsers() throws Exception {
        String state = stateFromPage();
        assertThat(callback(adminBrowser, "4242", "good-code", state + "x")).startsWith("400");
        assertThat(callback(adminBrowser, "4242", "good-code", "smalltech.9999999999.forged")).startsWith("400");

        String other = IdentityData.user(jdbc, "other@smalltech.in");
        IdentityData.member(jdbc, "smalltech", other, "admin");
        assertThat(callback(IdentityData.signIn(jdbc, other), "4242", "good-code", state)).startsWith("400");

        GITHUB.visible.clear();
        assertThat(callback(adminBrowser, "4242", "good-code", state))
                .isEqualTo("303 /admin/t/smalltech/connections?msg=not-yours");
        GITHUB.visible.add(FakeGitHub.INSTALLATION);
        assertThat(callback(adminBrowser, "4242", "bad-code", state))
                .isEqualTo("303 /admin/t/smalltech/connections?msg=not-yours");
        assertThat(callback(adminBrowser, null, null, state))
                .isEqualTo("303 /admin/t/smalltech/connections?msg=cancelled");
        assertThat(connections.find("smalltech", Connections.GITHUB)).isEmpty();
    }

    @Test
    void anInstallationBelongsToOneTenantAndMembersCannotConnect() throws Exception {
        jdbc.sql("INSERT INTO tenant (slug, name) VALUES ('acme', 'Acme')").update();
        connections.connect("acme", Connections.GITHUB, "4242", "smallTechOrg", null);
        assertThat(callback(adminBrowser, "4242", "good-code", stateFromPage()))
                .isEqualTo("303 /admin/t/smalltech/connections?msg=taken");

        String member = IdentityData.user(jdbc, "member@smalltech.in");
        IdentityData.member(jdbc, "smalltech", member, "member");
        assertThat(mvc.perform(get("/admin/t/smalltech/connections").cookie(IdentityData.signIn(jdbc, member).cookie()))
                .andReturn().getResponse().getStatus()).isEqualTo(403);
    }
}
