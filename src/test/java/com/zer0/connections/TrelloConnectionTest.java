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
import com.zer0.support.FakeTrello;
import com.zer0.support.IdentityData;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * SMA-219: a tenant admin pastes a Trello Power-Up API key and token on the connections page; Zer0 checks them with
 * Trello, keeps them encrypted, and lends them through the token exchange (audience trello) to a person's agent, or to
 * an agent's background job naming the tenant (trello:read only). A 401 on the periodic re-check marks the connection
 * broken until an admin reconnects.
 */
@SpringBootTest(properties = {
        "zer0.identity.oidc-clients=tools0=https://tools0.example/auth/zer0/callback;"
                + "sales0=https://sales0.example/auth/zer0/callback",
        "zer0.mcp.servers=tools0=http://127.0.0.1:1/mcp,sales0=http://127.0.0.1:1/mcp",
        "ZER0_OIDC_SECRET_TOOLS0=" + TrelloConnectionTest.TOOLS0_SECRET,
        "ZER0_OIDC_SECRET_SALES0=" + TrelloConnectionTest.SALES0_SECRET})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class TrelloConnectionTest {

    static final String TOOLS0_SECRET = "t0-oidc-secret-1234567890-abcdefghijklmn";
    static final String SALES0_SECRET = "s0-oidc-secret-1234567890-abcdefghijklmn";
    static final String RECONNECT = "http://localhost:8090/admin/t/smalltech/connections";
    static final FakeTrello TRELLO = start();

    static FakeTrello start() {
        try {
            return new FakeTrello();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry r) {
        r.add("zer0.google-connections.key", () -> Base64.getEncoder().encodeToString(new byte[32]));
        r.add("zer0.trello.api-url", TRELLO::base);
    }

    @AfterAll
    static void stop() {
        TRELLO.close();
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
    TrelloConnections trello;

    @Autowired
    ConnectionSecrets secrets;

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
        anaUser = directory.user(ana).orElseThrow();
        admin = IdentityData.user(jdbc, "admin@smalltech.in");
        IdentityData.member(jdbc, "smalltech", admin, "admin");
        adminBrowser = IdentityData.signIn(jdbc, admin);
        TRELLO.reset();
    }

    void link(String source, boolean enabled, String scopes) {
        jdbc.sql("DELETE FROM agent_link WHERE source_agent = ?").param(source).update();
        jdbc.sql("INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled) VALUES (?, ?, ?, ?, ?)")
                .param("smalltech").param(source).param("trello").param(scopes).param(enabled).update();
    }

    void connected() {
        trello.connect("smalltech", FakeTrello.KEY, FakeTrello.TOKEN, admin);
        TRELLO.requests.clear();
        TRELLO.memberCalls.set(0);
    }

    void stale() {
        jdbc.sql("UPDATE tenant_connection SET verified_at = now() - interval '11 minutes' WHERE provider = 'trello'")
                .update();
    }

    static String basic(String client, String secret) {
        return "Basic " + Base64.getEncoder().encodeToString((client + ":" + secret).getBytes(StandardCharsets.UTF_8));
    }

    MockHttpServletResponse borrow(String role, String scope) throws Exception {
        String identity = tokens.forAgentCall("tools0", anaUser, "smalltech", role, "U0SLACK");
        return mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic("tools0", TOOLS0_SECRET)).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", identity).param("subject_token_type", TokenExchange.TYPE_JWT)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", "trello")
                .param("scope", scope)).andReturn().getResponse();
    }

    /** A background job: subject = the tenant slug. Null parameters are left out. */
    MockHttpServletResponse background(String authorization, String tenant, String requested, String audience,
            String scope) throws Exception {
        MockHttpServletRequestBuilder req = post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", TokenExchange.GRANT_TYPE).param("subject_token", tenant)
                .param("subject_token_type", TokenExchange.TYPE_TENANT);
        if (authorization != null) {
            req.header("Authorization", authorization);
        }
        if (requested != null) {
            req.param("requested_token_type", requested);
        }
        if (audience != null) {
            req.param("audience", audience);
        }
        if (scope != null) {
            req.param("scope", scope);
        }
        return mvc.perform(req).andReturn().getResponse();
    }

    MockHttpServletResponse background(String scope) throws Exception {
        return background(basic("tools0", TOOLS0_SECRET), "smalltech", TokenExchange.TYPE_ACCESS_TOKEN, "trello",
                scope);
    }

    static JsonObject json(MockHttpServletResponse r) throws Exception {
        return JsonParser.parseString(r.getContentAsString()).getAsJsonObject();
    }

    static void assertError(MockHttpServletResponse r, int status, String error, String description) throws Exception {
        assertThat(r.getStatus()).isEqualTo(status);
        assertThat(json(r).get("error").getAsString()).isEqualTo(error);
        if (description != null) {
            assertThat(json(r).get("error_description").getAsString()).contains(description);
        }
    }

    String brokenReason() {
        return jdbc.sql("SELECT broken_reason FROM tenant_connection WHERE tenant = 'smalltech' AND provider = 'trello'")
                .query(String.class).optional().orElse(null);
    }

    // ---- lending to a person's agent ----

    @Test
    void anEnabledLinkLendsTheKeyAndTokenForFiveMinutesWithoutAskingTrelloWhenFresh(CapturedOutput out)
            throws Exception {
        connected();
        link("tools0", true, "trello:read trello:write");
        MockHttpServletResponse r = borrow("editor", "trello:read");
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getHeader("Cache-Control")).contains("no-store");
        JsonObject b = json(r);
        assertThat(b.get("access_token").getAsString()).isEqualTo(FakeTrello.TOKEN);
        assertThat(b.get("trello_key").getAsString()).isEqualTo(FakeTrello.KEY);
        assertThat(b.get("issued_token_type").getAsString()).isEqualTo(TokenExchange.TYPE_ACCESS_TOKEN);
        assertThat(b.get("token_type").getAsString()).isEqualTo("Bearer");
        assertThat(b.get("expires_in").getAsLong()).isEqualTo(300);
        assertThat(b.get("scope").getAsString()).isEqualTo("trello:read");
        assertThat(b.get("trello_account").getAsString()).isEqualTo(FakeTrello.USERNAME);
        assertThat(TRELLO.memberCalls.get()).isZero();
        assertThat(out.getOut()).contains("token_exchange client=tools0").contains("audience=trello")
                .contains("decision=allow reason=trello_token").doesNotContain(FakeTrello.TOKEN)
                .doesNotContain(FakeTrello.KEY);
        assertThat(json(borrow("editor", "trello:read trello:write")).get("scope").getAsString())
                .isEqualTo("trello:read trello:write");
    }

    @Test
    void writeNeedsTheEditorRoleOnTheCallingAgent() throws Exception {
        connected();
        link("tools0", true, "trello:read trello:write");
        jdbc.sql("UPDATE agent_role SET role = 'viewer' WHERE user_id = ? AND agent = 'tools0'").param(ana).update();
        assertError(borrow("viewer", "trello:write"), 400, "invalid_scope", "can only read on Trello");
        assertError(borrow("viewer", "trello:read trello:write"), 400, "invalid_scope", "editor role on tools0");
        assertThat(borrow("viewer", "trello:read").getStatus()).isEqualTo(200);
    }

    @Test
    void refusedWithoutAConnectionAnEnabledLinkOrAnAllowedScope() throws Exception {
        link("tools0", true, "trello:read");
        assertError(borrow("editor", "trello:read"), 400, "invalid_target",
                "Trello is not connected for smalltech. Ask a Zer0 admin to connect it at " + RECONNECT + ".");

        connected();
        assertError(borrow("editor", "trello:write"), 400, "invalid_scope",
                "Scope trello:write is not allowed for tools0 → trello.");
        assertError(borrow("editor", "github:read"), 400, "invalid_scope", null);

        link("tools0", false, "trello:read");
        assertError(borrow("editor", "trello:read"), 400, "invalid_target", "tools0 is not allowed to use Trello in "
                + "smalltech. Ask a Zer0 admin to enable the agent link tools0 → trello.");

        jdbc.sql("DELETE FROM agent_link").update();
        assertError(borrow("editor", "trello:read"), 400, "invalid_target", "tools0 is not allowed to use Trello");
        assertThat(TRELLO.requests).isEmpty();
    }

    @Test
    void trelloIsOnlyAnAccessTokenAudience() throws Exception {
        connected();
        link("tools0", true, "trello:read");
        String identity = tokens.forAgentCall("tools0", anaUser, "smalltech", "editor", "U0SLACK");
        MockHttpServletResponse r = mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic("tools0", TOOLS0_SECRET)).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", identity).param("subject_token_type", TokenExchange.TYPE_JWT)
                .param("audience", "trello").param("scope", "trello:read")).andReturn().getResponse();
        assertError(r, 400, "invalid_request", "audience github, google, trello or figma");
    }

    @Test
    void a401OnTheRecheckMarksTheConnectionBrokenUntilReconnected(CapturedOutput out) throws Exception {
        connected();
        link("tools0", true, "trello:read");
        stale();
        TRELLO.validToken = "ATTA" + "1".repeat(64);
        String sentence = "Trello no longer accepts Zer0's connection (invalid token). Ask a Zer0 admin to reconnect "
                + "it at " + RECONNECT + ".";
        MockHttpServletResponse r = borrow("editor", "trello:read");
        assertError(r, 400, "invalid_target", sentence);
        assertThat(json(r).get("error_description").getAsString()).isEqualTo(sentence);
        assertThat(TRELLO.memberCalls.get()).isEqualTo(1);
        assertThat(brokenReason()).isEqualTo("invalid token");
        assertThat(out.getOut()).contains("reason=connection_broken")
                .contains("connection_change tenant=smalltech provider=trello before=connected after=broken");

        // Broken: refused without asking Trello, even once Trello would accept again, and for background jobs too.
        TRELLO.validToken = FakeTrello.TOKEN;
        assertThat(json(borrow("editor", "trello:read")).get("error_description").getAsString()).isEqualTo(sentence);
        assertError(background("trello:read"), 400, "invalid_target", sentence);
        assertThat(TRELLO.memberCalls.get()).isEqualTo(1);

        // Reconnecting clears it.
        trello.connect("smalltech", FakeTrello.KEY, FakeTrello.TOKEN, admin);
        assertThat(brokenReason()).isNull();
        assertThat(borrow("editor", "trello:read").getStatus()).isEqualTo(200);
    }

    @Test
    void aTrelloOutageOnTheRecheckIsTemporaryAndChangesNothing() throws Exception {
        connected();
        link("tools0", true, "trello:read");
        stale();
        TRELLO.forceStatus = 503;
        assertError(borrow("editor", "trello:read"), 400, "temporarily_unavailable", "Try again");
        TRELLO.forceStatus = 403;
        TRELLO.forceBody = "unauthorized permission requested";
        assertError(borrow("editor", "trello:read"), 400, "temporarily_unavailable", "HTTP 403");
        assertThat(brokenReason()).isNull();

        TRELLO.forceStatus = 0;
        assertThat(borrow("editor", "trello:read").getStatus()).isEqualTo(200);
        int calls = TRELLO.memberCalls.get();
        assertThat(calls).isEqualTo(3);
        // Checked again just now: the next borrow does not ask Trello.
        assertThat(borrow("editor", "trello:read").getStatus()).isEqualTo(200);
        assertThat(TRELLO.memberCalls.get()).isEqualTo(calls);
        OffsetDateTime verified = jdbc.sql("SELECT verified_at FROM tenant_connection WHERE provider = 'trello'")
                .query(OffsetDateTime.class).single();
        assertThat(verified).isAfter(OffsetDateTime.now().minusMinutes(1));
    }

    @Test
    void aTokenPastItsExpiryIsBrokenWithoutAskingTrello() throws Exception {
        connected();
        link("tools0", true, "trello:read");
        jdbc.sql("UPDATE tenant_connection SET token_expires_at = now() - interval '1 minute' WHERE provider = 'trello'")
                .update();
        assertError(borrow("editor", "trello:read"), 400, "invalid_target", "(expired token)");
        assertThat(brokenReason()).isEqualTo("expired token");
        assertThat(TRELLO.requests).isEmpty();
    }

    @Test
    void theSecretIsStoredEncryptedAndBoundToItsTenant() throws Exception {
        connected();
        link("tools0", true, "trello:read");
        byte[] enc = jdbc.sql("SELECT secret_enc FROM tenant_connection WHERE provider = 'trello'").query(byte[].class)
                .single();
        String raw = new String(enc, StandardCharsets.ISO_8859_1);
        assertThat(raw).doesNotContain(FakeTrello.TOKEN).doesNotContain(FakeTrello.KEY);
        assertThat(secrets.decrypt(enc, "tenant_connection:trello:smalltech")).contains(FakeTrello.TOKEN)
                .contains(FakeTrello.KEY);

        // A row moved to another tenant cannot be read there.
        IdentityData.tenant(jdbc, "acme", "Acme");
        jdbc.sql("INSERT INTO tenant_connection (tenant, provider, external_id, account_login, secret_enc, verified_at) "
                + "VALUES ('acme', 'trello', ?, 'x', ?, now())").param(FakeTrello.MEMBER_ID).param(enc).update();
        jdbc.sql("INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled) "
                + "VALUES ('acme', 'tools0', 'trello', 'trello:read', true)").update();
        assertError(background(basic("tools0", TOOLS0_SECRET), "acme", TokenExchange.TYPE_ACCESS_TOKEN, "trello",
                "trello:read"), 400, "invalid_target", "Zer0 cannot read its Trello connection for acme");
    }

    // ---- background jobs: the tenant subject ----

    @Test
    void aBackgroundJobBorrowsReadForItsTenant(CapturedOutput out) throws Exception {
        connected();
        link("tools0", true, "trello:read");
        MockHttpServletResponse r = background("trello:read");
        assertThat(r.getStatus()).isEqualTo(200);
        JsonObject b = json(r);
        assertThat(b.get("access_token").getAsString()).isEqualTo(FakeTrello.TOKEN);
        assertThat(b.get("trello_key").getAsString()).isEqualTo(FakeTrello.KEY);
        assertThat(b.get("scope").getAsString()).isEqualTo("trello:read");
        assertThat(b.get("expires_in").getAsLong()).isEqualTo(300);
        assertThat(b.get("trello_account").getAsString()).isEqualTo(FakeTrello.USERNAME);
        assertThat(out.getOut()).contains("token_exchange client=tools0 sub=null tenant=smalltech audience=trello "
                + "scope=trello:read decision=allow reason=trello_token_background").doesNotContain(FakeTrello.TOKEN);
    }

    @Test
    void theTenantSubjectGivesOnlyTrelloReadAccessTokens() throws Exception {
        connected();
        link("tools0", true, "trello:read trello:write");
        String tools0 = basic("tools0", TOOLS0_SECRET);
        String access = TokenExchange.TYPE_ACCESS_TOKEN;
        assertError(background("trello:write"), 400, "invalid_scope", "A tenant subject allows only scope trello:read");
        assertError(background("trello:read trello:write"), 400, "invalid_scope", null);
        assertError(background(tools0, "smalltech", access, "trello", null), 400, "invalid_request", "scope");
        assertError(background(tools0, "smalltech", access, "github", "github:read"), 400, "invalid_request",
                "A tenant subject is only for Trello");
        assertError(background(tools0, "smalltech", access, "google", "google:gmail.read"), 400, "invalid_request",
                null);
        assertError(background(tools0, "smalltech", null, "trello", "trello:read"), 400, "invalid_request", null);
        assertError(background(tools0, "smalltech", TokenExchange.TYPE_JWT, "inbox0", "inbox0:invoices.read"), 400,
                "invalid_request", null);
        assertError(background(tools0, "smalltech", TokenExchange.TYPE_DELEGATION, null, null), 400,
                "invalid_request", null);
        // The mailbox subject is not a way into Trello either.
        MockHttpServletResponse mailbox = mvc.perform(post("/oauth2/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).header("Authorization", tools0)
                .param("grant_type", TokenExchange.GRANT_TYPE).param("subject_token", "ana@smalltech.in")
                .param("subject_token_type", TokenExchange.TYPE_MAILBOX).param("requested_token_type", access)
                .param("audience", "trello").param("scope", "trello:read")).andReturn().getResponse();
        assertError(mailbox, 400, "invalid_request", "A mailbox subject is only for a Google or Figma access token");
        assertThat(TRELLO.requests).isEmpty();
    }

    @Test
    void theTenantSubjectNeedsAnAuthenticatedAgentWithAnEnabledLinkInThatTenant() throws Exception {
        connected();
        link("tools0", true, "trello:read");
        // sales0 is an agent of the tenant but has no link to trello.
        assertError(background(basic("sales0", SALES0_SECRET), "smalltech", TokenExchange.TYPE_ACCESS_TOKEN, "trello",
                "trello:read"), 400, "invalid_target", "sales0 is not allowed to use Trello in smalltech");
        link("sales0", false, "trello:read");
        assertError(background(basic("sales0", SALES0_SECRET), "smalltech", TokenExchange.TYPE_ACCESS_TOKEN, "trello",
                "trello:read"), 400, "invalid_target", "sales0 is not allowed to use Trello");
        link("sales0", true, "");
        assertError(background(basic("sales0", SALES0_SECRET), "smalltech", TokenExchange.TYPE_ACCESS_TOKEN, "trello",
                "trello:read"), 400, "invalid_scope", "Scope trello:read is not allowed for sales0 → trello.");
        // Unknown tenants look like a missing link; a subject that is not a slug is invalid.
        assertError(background(basic("tools0", TOOLS0_SECRET), "nosuchtenant", TokenExchange.TYPE_ACCESS_TOKEN,
                "trello", "trello:read"), 400, "invalid_target", "tools0 is not allowed to use Trello in nosuchtenant");
        assertError(background(basic("tools0", TOOLS0_SECRET), "Not A Slug!", TokenExchange.TYPE_ACCESS_TOKEN,
                "trello", "trello:read"), 400, "invalid_grant", "tenant slug");
        // Not an authenticated agent: no credentials, a wrong secret, an unknown client.
        assertError(background(null, "smalltech", TokenExchange.TYPE_ACCESS_TOKEN, "trello", "trello:read"), 401,
                "invalid_client", null);
        assertError(background(basic("tools0", "wrong-secret-wrong-secret-wrong-secret"), "smalltech",
                TokenExchange.TYPE_ACCESS_TOKEN, "trello", "trello:read"), 401, "invalid_client", null);
        assertError(background(basic("intruder0", TOOLS0_SECRET), "smalltech", TokenExchange.TYPE_ACCESS_TOKEN,
                "trello", "trello:read"), 401, "invalid_client", null);
        assertThat(TRELLO.requests).isEmpty();
    }

    // ---- the connections page ----

    String pageHtml(IdentityData.Browser b) throws Exception {
        return mvc.perform(get("/admin/t/smalltech/connections").cookie(b.cookie())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    MockHttpServletResponse postForm(IdentityData.Browser b, String csrf, String... pairs) throws Exception {
        MockHttpServletRequestBuilder req = post("/admin/t/smalltech/connections")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).cookie(b.cookie());
        if (csrf != null) {
            req.param("_csrf", csrf);
        }
        for (int i = 0; i < pairs.length; i += 2) {
            req.param(pairs[i], pairs[i + 1]);
        }
        return mvc.perform(req).andReturn().getResponse();
    }

    MockHttpServletResponse connectForm(String key, String token) throws Exception {
        return postForm(adminBrowser, adminBrowser.csrf(), "action", "trello-connect", "trello_key", key,
                "trello_token", token);
    }

    @Test
    void anAdminConnectsTrelloByPastingKeyAndTokenAndDisconnects(CapturedOutput out) throws Exception {
        MockHttpServletResponse page = mvc.perform(get("/admin/t/smalltech/connections").cookie(adminBrowser.cookie()))
                .andReturn().getResponse();
        String html = page.getContentAsString();
        assertThat(html).contains("<h2>Trello</h2>").contains("Not connected.")
                .contains("https://trello.com/power-ups/admin")
                .contains("href=\"https://trello.com/1/authorize?expiration=never&amp;scope=read,write&amp;"
                        + "response_type=token&amp;name=Zer0&amp;key=\"")
                .contains("Get a token that never expires").contains("name=\"trello_key\" type=\"text\"")
                .contains("name=\"trello_token\" type=\"password\"").contains("<script>");
        // The page CSP allows exactly the one inline script, by hash.
        String script = html.substring(html.indexOf("<script>") + 8, html.indexOf("</script>"));
        String hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(script.getBytes(StandardCharsets.UTF_8)));
        assertThat(page.getHeader("Content-Security-Policy")).contains("default-src 'none'")
                .contains("script-src 'sha256-" + hash + "'");

        MockHttpServletResponse r = connectForm(" " + FakeTrello.KEY + " ", FakeTrello.TOKEN);
        assertThat(r.getStatus()).isEqualTo(303);
        assertThat(r.getHeader("Location")).isEqualTo("/admin/t/smalltech/connections?msg=trello-connected");
        html = pageHtml(adminBrowser);
        assertThat(html).contains("Connected to <b>" + FakeTrello.USERNAME + "</b>, by admin@smalltech.in")
                .contains("Token: never expires").contains("Last checked with Trello: 20")
                .contains("value=\"trello-disconnect\"").doesNotContain(FakeTrello.TOKEN).doesNotContain(FakeTrello.KEY)
                .doesNotContain("name=\"trello_token\"");
        assertThat(trello.find("smalltech")).get().extracting(TrelloConnections.Status::memberId)
                .isEqualTo(FakeTrello.MEMBER_ID);
        assertThat(out.getOut()).contains("connection_change tenant=smalltech provider=trello before=none after=trello:"
                + FakeTrello.MEMBER_ID + "@" + FakeTrello.USERNAME).doesNotContain(FakeTrello.TOKEN)
                .doesNotContain(FakeTrello.KEY);

        r = postForm(adminBrowser, adminBrowser.csrf(), "action", "trello-disconnect");
        assertThat(r.getHeader("Location")).isEqualTo("/admin/t/smalltech/connections?msg=trello-disconnected");
        assertThat(trello.find("smalltech")).isEmpty();
        assertThat(mvc.perform(get("/admin/t/smalltech/connections").param("msg", "trello-disconnected")
                .cookie(adminBrowser.cookie())).andReturn().getResponse().getContentAsString())
                .contains("Trello is disconnected").contains("Not connected.");
    }

    @Test
    void aRefusedConnectShowsTrellosReasonAndNeverEchoesTheSecrets() throws Exception {
        TRELLO.validToken = "ATTA" + "2".repeat(64);
        MockHttpServletResponse r = connectForm(FakeTrello.KEY, FakeTrello.TOKEN);
        assertThat(r.getStatus()).isEqualTo(400);
        String html = r.getContentAsString();
        assertThat(html).contains("Trello refused the key and token: invalid token.")
                .contains("name=\"trello_key\"").doesNotContain(FakeTrello.TOKEN).doesNotContain(FakeTrello.KEY);
        assertThat(trello.find("smalltech")).isEmpty();

        assertThat(connectForm("ffffffffffffffffffffffffffffffff", FakeTrello.TOKEN).getContentAsString())
                .contains("Trello refused the key and token: invalid key.");
        assertThat(connectForm("not a key", FakeTrello.TOKEN).getContentAsString())
                .contains("That is not a Trello API key");
        assertThat(connectForm(FakeTrello.KEY, "short").getContentAsString()).contains("That is not a Trello token");
        TRELLO.forceStatus = 502;
        assertThat(connectForm(FakeTrello.KEY, FakeTrello.TOKEN).getContentAsString())
                .contains("Trello is not answering properly (HTTP 502)");
        assertThat(trello.find("smalltech")).isEmpty();
    }

    @Test
    void theExpiryIsShownWithAWarningWhenClose() throws Exception {
        TRELLO.expires = OffsetDateTime.now().plusDays(5).toInstant().toString();
        connected();
        assertThat(pageHtml(adminBrowser)).contains("<span class=\"err\">expires ").contains("in less than 14 days");
        TRELLO.expires = OffsetDateTime.now().plusDays(60).toInstant().toString();
        connected();
        assertThat(pageHtml(adminBrowser)).contains("Token: expires ").doesNotContain("in less than 14 days");
    }

    @Test
    void aBrokenConnectionIsShownInRedWithTheFormToReconnect() throws Exception {
        connected();
        jdbc.sql("UPDATE tenant_connection SET broken_reason = 'expired token', broken_at = now() "
                + "WHERE provider = 'trello'").update();
        String html = pageHtml(adminBrowser);
        assertThat(html).contains("<p class=\"err\"><b>Trello refused the connection: expired token. Reconnect.</b></p>")
                .contains("Reconnect Trello").contains("name=\"trello_token\"").contains("value=\"trello-disconnect\"")
                .contains("<script>");
        assertThat(connectForm(FakeTrello.KEY, FakeTrello.TOKEN).getStatus()).isEqualTo(303);
        assertThat(pageHtml(adminBrowser)).doesNotContain("Trello refused the connection").contains("Connected to");
    }

    @Test
    void onlyOwnersAndAdminsWithAValidFormChangeTheConnection() throws Exception {
        String member = IdentityData.user(jdbc, "member@smalltech.in");
        IdentityData.member(jdbc, "smalltech", member, "member");
        IdentityData.Browser memberBrowser = IdentityData.signIn(jdbc, member);
        assertThat(mvc.perform(get("/admin/t/smalltech/connections").cookie(memberBrowser.cookie())).andReturn()
                .getResponse().getStatus()).isEqualTo(403);
        assertThat(postForm(memberBrowser, memberBrowser.csrf(), "action", "trello-connect", "trello_key",
                FakeTrello.KEY, "trello_token", FakeTrello.TOKEN).getStatus()).isEqualTo(403);
        assertThat(postForm(adminBrowser, null, "action", "trello-connect", "trello_key", FakeTrello.KEY,
                "trello_token", FakeTrello.TOKEN).getStatus()).isEqualTo(403);
        assertThat(postForm(adminBrowser, "wrong-csrf", "action", "trello-connect", "trello_key", FakeTrello.KEY,
                "trello_token", FakeTrello.TOKEN).getStatus()).isEqualTo(403);
        assertThat(trello.find("smalltech")).isEmpty();
        assertThat(TRELLO.requests).isEmpty();

        connected();
        assertThat(postForm(memberBrowser, memberBrowser.csrf(), "action", "trello-disconnect").getStatus())
                .isEqualTo(403);
        assertThat(postForm(adminBrowser, null, "action", "trello-disconnect").getStatus()).isEqualTo(403);
        assertThat(trello.find("smalltech")).isPresent();
    }

    @Test
    void theAgentLinksPageOffersTrelloAsATarget() throws Exception {
        String html = mvc.perform(get("/admin/t/smalltech/agent-links").cookie(adminBrowser.cookie()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("<option value=\"trello\"").contains("trello: trello:read trello:write");
    }

    @Test
    void aTrelloAccountMayServeTwoTenantsButGithubInstallationsStayUnique() {
        connected();
        IdentityData.tenant(jdbc, "acme", "Acme");
        trello.connect("acme", FakeTrello.KEY, FakeTrello.TOKEN, null);
        assertThat(trello.find("acme")).isPresent();
        assertThat(trello.find("smalltech")).isPresent();
    }
}
