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
import com.zer0.support.FakeFigma;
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
 * spec/identity.md C.6: a tenant admin stores a Figma personal access token on the connections page, and content0
 * borrows it through the token exchange (audience figma, scope figma:read), for a person or a background job, with
 * every rule checked per call.
 */
@SpringBootTest(properties = {
        "zer0.identity.oidc-clients=content0=https://content0.example/auth/zer0/callback",
        "zer0.mcp.servers=tools0=http://127.0.0.1:1/mcp",
        "ZER0_OIDC_SECRET_CONTENT0=" + FigmaConnectionTest.CONTENT0_SECRET})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class FigmaConnectionTest {

    static final String CONTENT0_SECRET = "c0-content0-secret-1234567890-abcdefghij";
    static final FakeFigma FIGMA = start();

    static FakeFigma start() {
        try {
            return new FakeFigma();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry r) {
        r.add("zer0.figma.connections-key", () -> Base64.getEncoder().encodeToString(new byte[32]));
        r.add("zer0.figma.api-url", FIGMA::base);
    }

    @AfterAll
    static void stop() {
        FIGMA.close();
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
    FigmaConnections figma;

    String ana;
    String admin;
    IdentityData.Browser adminBrowser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        clients.syncFromEnvironment();
        FIGMA.reset();
        figma.forgetChecks();
        ana = IdentityData.user(jdbc, "ana@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "content0", "viewer");
        admin = IdentityData.user(jdbc, "admin@smalltech.in");
        IdentityData.member(jdbc, "smalltech", admin, "admin");
        adminBrowser = IdentityData.signIn(jdbc, admin);
    }

    void link(boolean enabled, String scopes) {
        jdbc.sql("DELETE FROM agent_link").update();
        jdbc.sql("INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled) VALUES (?, ?, ?, ?, ?)")
                .param("smalltech").param("content0").param("figma").param(scopes).param(enabled).update();
    }

    void connected() {
        assertThat(figma.save("smalltech", FakeFigma.TOKEN, admin)).isEqualTo(FigmaConnections.Saved.DONE);
    }

    String basic() {
        return "Basic " + Base64.getEncoder().encodeToString(("content0:" + CONTENT0_SECRET)
                .getBytes(StandardCharsets.UTF_8));
    }

    MockHttpServletResponse borrow(String userId, String scope) throws Exception {
        String identity = tokens.forAgentCall("content0", directory.user(userId).orElseThrow(), "smalltech", "viewer",
                "U0SLACK");
        return mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic()).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", identity).param("subject_token_type", TokenExchange.TYPE_JWT)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", "figma")
                .param("scope", scope)).andReturn().getResponse();
    }

    /** A background job of content0 (nobody asking) names a person by email, as E.4. */
    MockHttpServletResponse borrowInBackground(String email, String scope) throws Exception {
        return mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic()).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", email).param("subject_token_type", TokenExchange.TYPE_MAILBOX)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", "figma")
                .param("scope", scope)).andReturn().getResponse();
    }

    static JsonObject json(MockHttpServletResponse r) throws Exception {
        return JsonParser.parseString(r.getContentAsString()).getAsJsonObject();
    }

    // ---- lending ----

    @Test
    void aViewerBorrowsTheTenantsFigmaTokenThroughAnEnabledLink(CapturedOutput out) throws Exception {
        connected();
        link(true, "figma:read");
        MockHttpServletResponse r = borrow(ana, "figma:read");
        assertThat(r.getStatus()).isEqualTo(200);
        JsonObject b = json(r);
        assertThat(b.keySet()).containsExactly("access_token", "issued_token_type", "token_type", "expires_in", "scope",
                "figma_account", "figma_header");
        assertThat(b.get("access_token").getAsString()).isEqualTo(FakeFigma.TOKEN);
        assertThat(b.get("issued_token_type").getAsString()).isEqualTo(TokenExchange.TYPE_ACCESS_TOKEN);
        assertThat(b.get("token_type").getAsString()).isEqualTo("Bearer");
        assertThat(b.get("expires_in").getAsLong()).isEqualTo(3600L);
        assertThat(b.get("scope").getAsString()).isEqualTo("figma:read");
        assertThat(b.get("figma_account").getAsString()).isEqualTo("ana@smalltech.in");
        assertThat(b.get("figma_header").getAsString()).isEqualTo("X-Figma-Token");
        // Checked with Figma when stored; not again within 10 minutes.
        int calls = FIGMA.meCalls.get();
        assertThat(borrow(ana, "figma:read").getStatus()).isEqualTo(200);
        assertThat(FIGMA.meCalls.get()).isEqualTo(calls);
        assertThat(out.getOut()).contains("token_exchange client=content0").contains("audience=figma")
                .contains("decision=allow reason=figma_token").doesNotContain(FakeFigma.TOKEN);
    }

    @Test
    void notConnectedIsInvalidTargetWithWhereToConnect() throws Exception {
        link(true, "figma:read");
        MockHttpServletResponse r = borrow(ana, "figma:read");
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(json(r).get("error").getAsString()).isEqualTo("invalid_target");
        assertThat(json(r).get("error_description").getAsString())
                .contains("Figma is not connected for smalltech").contains("/admin/t/smalltech/connections");
    }

    @Test
    void refusedWithoutAnEnabledLinkOrAnAllowedScope() throws Exception {
        connected();
        link(true, "");
        MockHttpServletResponse scope = borrow(ana, "figma:read");
        assertThat(json(scope).get("error").getAsString()).isEqualTo("invalid_scope");
        assertThat(json(scope).get("error_description").getAsString())
                .isEqualTo("Scope figma:read is not allowed for content0 → figma.");

        link(true, "figma:read");
        assertThat(json(borrow(ana, "figma:write")).get("error").getAsString()).isEqualTo("invalid_scope");

        link(false, "figma:read");
        MockHttpServletResponse disabled = borrow(ana, "figma:read");
        assertThat(json(disabled).get("error").getAsString()).isEqualTo("invalid_target");
        assertThat(json(disabled).get("error_description").getAsString())
                .contains("content0 is not allowed to use Figma");

        jdbc.sql("DELETE FROM agent_link").update();
        assertThat(json(borrow(ana, "figma:read")).get("error").getAsString()).isEqualTo("invalid_target");
    }

    @Test
    void aPersonWithoutARoleOnTheCallingAgentGetsNothing() throws Exception {
        connected();
        link(true, "figma:read");
        jdbc.sql("DELETE FROM agent_role WHERE user_id = ? AND agent = 'content0'").param(ana).update();
        MockHttpServletResponse r = borrow(ana, "figma:read");
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(json(r).get("error").getAsString()).isEqualTo("invalid_grant");
        assertThat(json(r).get("error_description").getAsString()).contains("has no access to content0");
    }

    @Test
    void figmaIsOnlyAnAccessTokenAudience() throws Exception {
        connected();
        link(true, "figma:read");
        String identity = tokens.forAgentCall("content0", directory.user(ana).orElseThrow(), "smalltech", "viewer",
                "U0SLACK");
        MockHttpServletResponse r = mvc.perform(post("/oauth2/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).header("Authorization", basic())
                .param("grant_type", TokenExchange.GRANT_TYPE).param("subject_token", identity)
                .param("subject_token_type", TokenExchange.TYPE_JWT).param("audience", "figma")
                .param("scope", "figma:read")).andReturn().getResponse();
        assertThat(json(r).get("error").getAsString()).isEqualTo("invalid_request");
    }

    @Test
    void aBackgroundJobBorrowsFigmaForSomeoneWithARoleOnTheAgent(CapturedOutput out) throws Exception {
        connected();
        link(true, "figma:read");
        MockHttpServletResponse r = borrowInBackground("Ana@smalltech.in", "figma:read");
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(json(r).get("access_token").getAsString()).isEqualTo(FakeFigma.TOKEN);
        assertThat(out.getOut()).contains("reason=figma_token_background");

        String bob = IdentityData.user(jdbc, "bob@smalltech.in");
        IdentityData.member(jdbc, "smalltech", bob, "member");
        assertThat(json(borrowInBackground("bob@smalltech.in", "figma:read")).get("error_description").getAsString())
                .contains("has no access to content0");
        assertThat(json(borrowInBackground("nobody@smalltech.in", "figma:read")).get("error").getAsString())
                .isEqualTo("invalid_grant");
    }

    @Test
    void aTokenFigmaNoLongerAcceptsOrAFigmaOutageIsRefusedPlainly() throws Exception {
        connected();
        link(true, "figma:read");
        figma.forgetChecks();
        FIGMA.down.set(true);
        MockHttpServletResponse down = borrow(ana, "figma:read");
        assertThat(json(down).get("error").getAsString()).isEqualTo("temporarily_unavailable");

        FIGMA.down.set(false);
        FIGMA.accounts.remove(FakeFigma.TOKEN);
        MockHttpServletResponse revoked = borrow(ana, "figma:read");
        assertThat(json(revoked).get("error").getAsString()).isEqualTo("invalid_target");
        assertThat(json(revoked).get("error_description").getAsString())
                .contains("Figma no longer accepts the token stored for smalltech");
    }

    // ---- the connections page ----

    String page() throws Exception {
        return mvc.perform(get("/admin/t/smalltech/connections").cookie(adminBrowser.cookie()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    String change(IdentityData.Browser b, String action, String token) throws Exception {
        var req = post("/admin/t/smalltech/connections").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .cookie(b.cookie()).param("_csrf", b.csrf()).param("action", action);
        if (token != null) {
            req.param("figma_token", token);
        }
        MockHttpServletResponse r = mvc.perform(req).andReturn().getResponse();
        return r.getStatus() == 303 ? r.getHeader("Location") : String.valueOf(r.getStatus());
    }

    @Test
    void anAdminStoresReplacesAndRemovesTheToken(CapturedOutput out) throws Exception {
        assertThat(page()).contains("<h2>Figma</h2>").contains("Not connected").contains("Connect Figma");

        assertThat(change(adminBrowser, "figma-save", " ")).endsWith("?msg=figma-empty");
        assertThat(change(adminBrowser, "figma-save", "figd_not_a_real_token")).endsWith("?msg=figma-rejected");
        assertThat(figma.find("smalltech")).isEmpty();

        assertThat(change(adminBrowser, "figma-save", FakeFigma.TOKEN)).endsWith("?msg=figma-connected");
        assertThat(figma.find("smalltech")).get().extracting(FigmaConnections.Connection::account)
                .isEqualTo("ana@smalltech.in");
        String html = page();
        assertThat(html).contains("Connected as <b>ana@smalltech.in</b>").contains("admin@smalltech.in")
                .contains("Replace token").doesNotContain(FakeFigma.TOKEN);
        // Stored encrypted: the token's bytes are not in the row.
        byte[] enc = jdbc.sql("SELECT token_enc FROM figma_connection WHERE tenant = 'smalltech'").query(byte[].class)
                .single();
        assertThat(new String(enc, StandardCharsets.ISO_8859_1)).doesNotContain(FakeFigma.TOKEN);

        assertThat(change(adminBrowser, "figma-save", FakeFigma.TOKEN2)).endsWith("?msg=figma-connected");
        link(true, "figma:read");
        JsonObject lent = json(borrow(ana, "figma:read"));
        assertThat(lent.get("access_token").getAsString()).isEqualTo(FakeFigma.TOKEN2);
        assertThat(lent.get("figma_account").getAsString()).isEqualTo("design@smalltech.in");

        FIGMA.down.set(true);
        assertThat(change(adminBrowser, "figma-save", FakeFigma.TOKEN)).endsWith("?msg=figma-error");
        FIGMA.down.set(false);

        assertThat(change(adminBrowser, "figma-remove", null)).endsWith("?msg=figma-removed");
        assertThat(figma.find("smalltech")).isEmpty();
        assertThat(json(borrow(ana, "figma:read")).get("error_description").getAsString())
                .contains("Figma is not connected for smalltech");
        assertThat(out.getOut()).contains("connection_change tenant=smalltech provider=figma before=none "
                + "after=figma@ana@smalltech.in")
                .contains("provider=figma before=figma@design@smalltech.in after=none")
                .doesNotContain(FakeFigma.TOKEN2);
    }

    @Test
    void membersCannotSeeOrChangeTheFigmaConnection() throws Exception {
        String member = IdentityData.user(jdbc, "member@smalltech.in");
        IdentityData.member(jdbc, "smalltech", member, "member");
        IdentityData.Browser m = IdentityData.signIn(jdbc, member);
        assertThat(mvc.perform(get("/admin/t/smalltech/connections").cookie(m.cookie())).andReturn().getResponse()
                .getStatus()).isEqualTo(403);
        assertThat(change(m, "figma-save", FakeFigma.TOKEN)).isEqualTo("403");
        assertThat(figma.find("smalltech")).isEmpty();
    }

    @Test
    void theAgentLinksPageOffersFigmaAsATargetForContent0() throws Exception {
        String html = mvc.perform(get("/admin/t/smalltech/agent-links").cookie(adminBrowser.cookie()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("<option value=\"figma\"").contains("<option value=\"content0\"")
                .contains("figma: figma:read");
        jdbc.sql("DELETE FROM agent_link").update();
        String location = mvc.perform(post("/admin/t/smalltech/agent-links")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).cookie(adminBrowser.cookie())
                .param("_csrf", adminBrowser.csrf()).param("action", "add").param("source", "content0")
                .param("target", "figma")).andReturn().getResponse().getHeader("Location");
        assertThat(location).isEqualTo("/admin/t/smalltech/agent-links?msg=added");
    }
}
