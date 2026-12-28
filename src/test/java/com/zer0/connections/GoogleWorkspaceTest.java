package com.zer0.connections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.identity.Directory;
import com.zer0.identity.IdentityTokens;
import com.zer0.identity.OidcClients;
import com.zer0.identity.TokenExchange;
import com.zer0.support.FakeGoogle;
import com.zer0.support.IdentityData;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * SMA-190: Google Workspace through Zer0's own delegation identity. The tenant admin approves Zer0's client ID once
 * and checks it on the Connections page; agents then borrow tokens that act as the person asking (email in the
 * tenant's domain). Nobody else connects anything.
 */
@SpringBootTest(properties = {
        "zer0.identity.oidc-clients=tools0=https://tools0.example/auth/zer0/callback;"
                + "content0=https://content0.example/auth/zer0/callback",
        "ZER0_OIDC_SECRET_CONTENT0=" + GoogleWorkspaceTest.CONTENT0_SECRET,
        "zer0.mcp.servers=tools0=http://127.0.0.1:1/mcp",
        "ZER0_OIDC_SECRET_TOOLS0=" + GoogleWorkspaceTest.TOOLS0_SECRET,
        "zer0.google-workspace.service-account=zer0-workspace@test.iam.gserviceaccount.com",
        "zer0.google-workspace.client-id=118295084311257856308"})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class GoogleWorkspaceTest {

    static final String TOOLS0_SECRET = "t0-oidc-secret-1234567890-abcdefghijklmn";
    static final String CONTENT0_SECRET = "c0-content0-secret-1234567890-abcdefghij";
    static final String DRIVE_READ = "https://www.googleapis.com/auth/drive.readonly";
    static final String GMAIL_READ = "https://www.googleapis.com/auth/gmail.readonly";
    static final String DRIVE = "https://www.googleapis.com/auth/drive";
    static final FakeGoogle GOOGLE = start();

    static FakeGoogle start() {
        try {
            return new FakeGoogle();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry r) {
        r.add("zer0.identity.google.client-id", () -> FakeGoogle.CLIENT_ID);
        r.add("zer0.identity.google.client-secret", () -> FakeGoogle.CLIENT_SECRET);
        r.add("zer0.identity.google.token-uri", () -> GOOGLE.base() + "/token");
        r.add("zer0.identity.google.jwks-uri", () -> GOOGLE.base() + "/jwks");
        r.add("zer0.google-workspace.iam-base", GOOGLE::base);
        r.add("zer0.google-workspace.metadata-token-url", () -> GOOGLE.base() + "/metadata/token");
        r.add("zer0.google-connections.key", () -> Base64.getEncoder().encodeToString(new byte[32]));
    }

    @AfterAll
    static void stop() {
        GOOGLE.close();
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
    GoogleWorkspace workspace;

    String ana;
    IdentityData.Browser admin;
    IdentityData.Browser anaBrowser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        jdbc.sql("UPDATE tenant SET google_workspace_scopes = '{}', google_workspace_checked_at = NULL").update();
        clients.syncFromEnvironment();
        ana = IdentityData.user(jdbc, "ana@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "tools0", "editor");
        anaBrowser = IdentityData.signIn(jdbc, ana);
        String boss = IdentityData.user(jdbc, "boss@smalltech.in");
        IdentityData.member(jdbc, "smalltech", boss, "admin");
        admin = IdentityData.signIn(jdbc, boss);
        GOOGLE.approvedScopes.clear();
        GOOGLE.delegatedAs.clear();
        GOOGLE.signedFor.clear();
        workspace.turnOff("smalltech", "test");
        jdbc.sql("INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled) VALUES "
                + "('smalltech', 'tools0', 'google', 'google:gmail.read google:drive', true)").update();
    }

    String connectionsPage() throws Exception {
        return mvc.perform(get("/admin/t/smalltech/connections").cookie(admin.cookie())).andReturn().getResponse()
                .getContentAsString();
    }

    String check() throws Exception {
        return mvc.perform(post("/admin/t/smalltech/connections").cookie(admin.cookie()).param("_csrf", admin.csrf())
                .param("action", "workspace-check")).andReturn().getResponse().getHeader("Location");
    }

    MockHttpServletResponse borrow(String userId, String scope) throws Exception {
        Directory.AppUser u = directory.user(userId).orElseThrow();
        String identity = tokens.forAgentCall("tools0", u, "smalltech", "editor", "U0SLACK");
        String basic = "Basic " + Base64.getEncoder().encodeToString(("tools0:" + TOOLS0_SECRET)
                .getBytes(StandardCharsets.UTF_8));
        return mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", identity).param("subject_token_type", TokenExchange.TYPE_JWT)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", "google")
                .param("scope", scope)).andReturn().getResponse();
    }

    /** A background job of tools0 asks for a mailbox by email (SMA-235): no person's token. */
    MockHttpServletResponse borrowMailbox(String email, String scope, String audience) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(("tools0:" + TOOLS0_SECRET)
                .getBytes(StandardCharsets.UTF_8));
        return mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", email).param("subject_token_type", TokenExchange.TYPE_MAILBOX)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", audience)
                .param("scope", scope)).andReturn().getResponse();
    }

    static JsonObject json(MockHttpServletResponse r) throws Exception {
        return JsonParser.parseString(r.getContentAsString()).getAsJsonObject();
    }

    @Test
    void thePageShowsTheClientIdAndScopesToApprove() throws Exception {
        assertThat(connectionsPage()).contains("<h2>Google Workspace</h2>").contains("Off.")
                .contains("<code>118295084311257856308</code>").contains(GMAIL_READ + "," )
                .contains("Check and turn on");
    }

    @Test
    void checkingRecordsWhatTheAdminApprovedAndTurnsItOn() throws Exception {
        assertThat(check()).endsWith("msg=workspace-none");
        assertThat(workspace.approved("smalltech")).isEmpty();

        GOOGLE.approvedScopes.add(GMAIL_READ);
        GOOGLE.approvedScopes.add(DRIVE);
        assertThat(check()).endsWith("msg=workspace-on");
        assertThat(workspace.approved("smalltech")).containsExactlyInAnyOrder(GMAIL_READ, DRIVE);
        assertThat(GOOGLE.signedFor).allMatch(p -> p.endsWith("zer0-workspace@test.iam.gserviceaccount.com:signJwt"));
        assertThat(connectionsPage()).contains("On for <b>smalltech.in</b>").contains("gmail.readonly")
                .contains("Turn off");
    }

    @Test
    void agentsBorrowAsThePersonAskingWithNothingConnectedByThem() throws Exception {
        GOOGLE.approvedScopes.add(GMAIL_READ);
        GOOGLE.approvedScopes.add(DRIVE);
        check();
        MockHttpServletResponse r = borrow(ana, "google:gmail.read");
        assertThat(r.getStatus()).isEqualTo(200);
        JsonObject b = json(r);
        assertThat(b.get("access_token").getAsString()).startsWith("ya29.dwd-");
        assertThat(b.get("google_access").getAsString()).isEqualTo("workspace");
        assertThat(GOOGLE.delegatedAs).contains("ana@smalltech.in " + GMAIL_READ);
        // Cached: a second call does not ask Google again.
        int before = GOOGLE.delegatedAs.size();
        assertThat(json(borrow(ana, "google:gmail.read")).get("access_token").getAsString())
                .isEqualTo(b.get("access_token").getAsString());
        assertThat(GOOGLE.delegatedAs).hasSize(before);
        // Ana sees no Google section to connect on /me: the organisation's access covers her.
        assertThat(mvc.perform(get("/me").cookie(anaBrowser.cookie())).andReturn().getResponse()
                .getContentAsString()).doesNotContain("Connect Google");
    }

    @Test
    void aScopeTheAdminDidNotApproveIsRefusedPlainly() throws Exception {
        GOOGLE.approvedScopes.add(GMAIL_READ);
        check();
        assertThat(json(borrow(ana, "google:drive")).get("error_description").getAsString())
                .contains("Google Workspace admin has not approved this for Zer0 yet");
    }

    @Test
    void peopleOutsideTheDomainFallBackToTheirOwnConnection() throws Exception {
        GOOGLE.approvedScopes.add(GMAIL_READ);
        check();
        String guest = IdentityData.user(jdbc, "guest@gmail.com");
        IdentityData.member(jdbc, "smalltech", guest, "member");
        IdentityData.role(jdbc, "smalltech", guest, "tools0", "editor");
        assertThat(json(borrow(guest, "google:gmail.read")).get("error_description").getAsString())
                .contains("Google is not connected for you");
        assertThat(GOOGLE.delegatedAs).noneMatch(d -> d.startsWith("guest@"));
    }

    @Test
    void turningOffStopsLendingAndOnlyAdminsInTheDomainCanCheck() throws Exception {
        GOOGLE.approvedScopes.add(GMAIL_READ);
        check();
        mvc.perform(post("/admin/t/smalltech/connections").cookie(admin.cookie()).param("_csrf", admin.csrf())
                .param("action", "workspace-off"));
        assertThat(workspace.approved("smalltech")).isEmpty();
        assertThat(json(borrow(ana, "google:gmail.read")).get("error_description").getAsString())
                .contains("Google is not connected for you");
        assertThat(mvc.perform(post("/admin/t/smalltech/connections").cookie(anaBrowser.cookie())
                .param("_csrf", anaBrowser.csrf()).param("action", "workspace-check")).andReturn().getResponse()
                .getStatus()).isEqualTo(403);
    }

    @Test
    void aBackgroundJobBorrowsTheMailboxOfSomeoneWithARoleOnTheAgent() throws Exception {
        GOOGLE.approvedScopes.add(GMAIL_READ);
        GOOGLE.approvedScopes.add(DRIVE);
        check();

        MockHttpServletResponse r = borrowMailbox("Ana@smalltech.in", "google:gmail.read", "google");

        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(json(r).get("google_access").getAsString()).isEqualTo("workspace");
        assertThat(json(r).get("google_email").getAsString()).isEqualTo("ana@smalltech.in");
        assertThat(GOOGLE.delegatedAs).contains("ana@smalltech.in " + GMAIL_READ);
    }

    @Test
    void aBackgroundJobGetsNoMailboxWithoutARoleTheRightScopeOrAKnownPerson() throws Exception {
        GOOGLE.approvedScopes.add(GMAIL_READ);
        GOOGLE.approvedScopes.add(DRIVE);
        check();
        String bob = IdentityData.user(jdbc, "bob@smalltech.in");
        IdentityData.member(jdbc, "smalltech", bob, "member");
        String carl = IdentityData.user(jdbc, "carl@smalltech.in");
        IdentityData.member(jdbc, "smalltech", carl, "member");
        IdentityData.role(jdbc, "smalltech", carl, "tools0", "viewer");

        assertThat(json(borrowMailbox("bob@smalltech.in", "google:gmail.read", "google")).get("error_description")
                .getAsString()).contains("has no access to tools0");
        assertThat(json(borrowMailbox("carl@smalltech.in", "google:drive", "google")).get("error_description")
                .getAsString()).contains("changes need the editor role");
        assertThat(json(borrowMailbox("ana@smalltech.in", "google:gmail.modify", "google")).get("error_description")
                .getAsString()).contains("not allowed for tools0");
        assertThat(json(borrowMailbox("nobody@smalltech.in", "google:gmail.read", "google")).get("error")
                .getAsString()).isEqualTo("invalid_grant");
        assertThat(json(borrowMailbox("ana@smalltech.in", "github:read", "github")).get("error").getAsString())
                .isEqualTo("invalid_request");
        assertThat(GOOGLE.delegatedAs).noneMatch(d -> d.startsWith("bob@") || d.startsWith("carl@"));
    }

    /** content0 borrows Drive read (Google Docs and Drive files as brand sources) the way sales0 borrows Gmail. */
    MockHttpServletResponse borrowAsContent0(String subject, String subjectType, String scope) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(("content0:" + CONTENT0_SECRET)
                .getBytes(StandardCharsets.UTF_8));
        return mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", subject).param("subject_token_type", subjectType)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", "google")
                .param("scope", scope)).andReturn().getResponse();
    }

    @Test
    void content0ReadsDriveForAViewerAndForItsBackgroundJobsOnceItsLinkIsEnabled() throws Exception {
        GOOGLE.approvedScopes.add(DRIVE_READ);
        check();
        IdentityData.role(jdbc, "smalltech", ana, "content0", "viewer");
        String identity = tokens.forAgentCall("content0", directory.user(ana).orElseThrow(), "smalltech", "viewer",
                "U0SLACK");
        MockHttpServletResponse noLink = borrowAsContent0(identity, TokenExchange.TYPE_JWT, "google:drive.read");
        assertThat(json(noLink).get("error_description").getAsString())
                .contains("content0 is not allowed to use Google");

        jdbc.sql("INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled) VALUES "
                + "('smalltech', 'content0', 'google', 'google:drive.read', true)").update();
        String identity2 = tokens.forAgentCall("content0", directory.user(ana).orElseThrow(), "smalltech", "viewer",
                "U0SLACK");
        MockHttpServletResponse r = borrowAsContent0(identity2, TokenExchange.TYPE_JWT, "google:drive.read");
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(json(r).get("google_email").getAsString()).isEqualTo("ana@smalltech.in");
        assertThat(GOOGLE.delegatedAs).contains("ana@smalltech.in " + DRIVE_READ);

        MockHttpServletResponse background = borrowAsContent0("ana@smalltech.in", TokenExchange.TYPE_MAILBOX,
                "google:drive.read");
        assertThat(background.getStatus()).isEqualTo(200);
        assertThat(json(background).get("scope").getAsString()).isEqualTo("google:drive.read");
        // Changing Drive is not on content0's link.
        assertThat(json(borrowAsContent0("ana@smalltech.in", TokenExchange.TYPE_MAILBOX, "google:drive"))
                .get("error").getAsString()).isEqualTo("invalid_scope");
    }

    @Test
    void anAdminCanPickGoogleAsALinkTarget() throws Exception {
        jdbc.sql("DELETE FROM agent_link WHERE target_agent = 'google'").update();
        String page = mvc.perform(get("/admin/t/smalltech/agent-links").cookie(admin.cookie())).andReturn()
                .getResponse().getContentAsString();
        assertThat(page).contains("<option value=\"google\">google</option>");

        mvc.perform(post("/admin/t/smalltech/agent-links").cookie(admin.cookie()).param("_csrf", admin.csrf())
                .param("action", "add").param("source", "tools0").param("target", "google"));

        assertThat(jdbc.sql("SELECT count(*) FROM agent_link WHERE source_agent = 'tools0' AND target_agent = 'google'")
                .query(Long.class).single()).isEqualTo(1);
    }
}
