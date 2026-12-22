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
import com.zer0.support.FakeLinkedIn;
import com.zer0.support.IdentityData;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * spec/identity.md C.7: a tenant admin stores the tenant's own LinkedIn app, a page admin connects through LinkedIn
 * OAuth, the admin chooses the page, and content0 borrows the token through the token exchange (audience linkedin,
 * scopes linkedin:post for editors and linkedin:read for viewers), for a person or a background job. LinkedIn is
 * faked: no live calls.
 */
@SpringBootTest(properties = {
        "zer0.identity.oidc-clients=content0=https://content0.example/auth/zer0/callback",
        "zer0.mcp.servers=tools0=http://127.0.0.1:1/mcp",
        "ZER0_OIDC_SECRET_CONTENT0=" + LinkedInConnectionTest.CONTENT0_SECRET})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class LinkedInConnectionTest {

    static final String CONTENT0_SECRET = "c0-content0-secret-1234567890-abcdefghij";
    static final FakeLinkedIn LINKEDIN = start();

    static FakeLinkedIn start() {
        try {
            return new FakeLinkedIn();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry r) {
        r.add("zer0.linkedin.enabled", () -> "true");
        r.add("zer0.linkedin.connections-key", () -> Base64.getEncoder().encodeToString(new byte[32]));
        r.add("zer0.linkedin.api-url", LINKEDIN::base);
        r.add("zer0.linkedin.oauth-url", LINKEDIN::base);
    }

    @AfterAll
    static void stop() {
        LINKEDIN.close();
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
    LinkedInConnections linkedin;

    String ana;
    String vic;
    String admin;
    IdentityData.Browser adminBrowser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        clients.syncFromEnvironment();
        LINKEDIN.reset();
        ana = IdentityData.user(jdbc, "ana@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "content0", "editor");
        vic = IdentityData.user(jdbc, "vic@smalltech.in");
        IdentityData.member(jdbc, "smalltech", vic, "member");
        IdentityData.role(jdbc, "smalltech", vic, "content0", "viewer");
        admin = IdentityData.user(jdbc, "admin@smalltech.in");
        IdentityData.member(jdbc, "smalltech", admin, "admin");
        adminBrowser = IdentityData.signIn(jdbc, admin);
    }

    void link(String tenant, boolean enabled, String scopes) {
        jdbc.sql("DELETE FROM agent_link WHERE tenant = ?").param(tenant).update();
        jdbc.sql("INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled) VALUES (?, ?, ?, ?, ?)")
                .param(tenant).param("content0").param("linkedin").param(scopes).param(enabled).update();
    }

    void link(boolean enabled, String scopes) {
        link("smalltech", enabled, scopes);
    }

    /** App stored, connected through the callback, page 1001 chosen. */
    void connected() throws Exception {
        assertThat(linkedin.saveApp("smalltech", FakeLinkedIn.CLIENT_ID, FakeLinkedIn.CLIENT_SECRET, admin))
                .isEqualTo(LinkedInConnections.Result.DONE);
        assertThat(callback(adminBrowser, FakeLinkedIn.CODE, stateFromPage(adminBrowser), null))
                .endsWith("?msg=linkedin-connected");
        assertThat(linkedin.choose("smalltech", "1001", admin)).isEqualTo(LinkedInConnections.Result.DONE);
    }

    void accessExpiresIn(String interval) {
        jdbc.sql("UPDATE linkedin_connection SET access_expires_at = now() + CAST(? AS interval) WHERE tenant = ?")
                .param(interval).param("smalltech").update();
    }

    String basic() {
        return "Basic " + Base64.getEncoder().encodeToString(("content0:" + CONTENT0_SECRET)
                .getBytes(StandardCharsets.UTF_8));
    }

    MockHttpServletResponse borrow(String userId, String tenant, String scope) throws Exception {
        String identity = tokens.forAgentCall("content0", directory.user(userId).orElseThrow(), tenant, "viewer",
                "U0SLACK");
        return mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic()).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", identity).param("subject_token_type", TokenExchange.TYPE_JWT)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", "linkedin")
                .param("scope", scope)).andReturn().getResponse();
    }

    MockHttpServletResponse borrow(String userId, String scope) throws Exception {
        return borrow(userId, "smalltech", scope);
    }

    MockHttpServletResponse borrowInBackground(String email, String scope) throws Exception {
        return mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic()).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", email).param("subject_token_type", TokenExchange.TYPE_MAILBOX)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", "linkedin")
                .param("scope", scope)).andReturn().getResponse();
    }

    static JsonObject json(MockHttpServletResponse r) throws Exception {
        return JsonParser.parseString(r.getContentAsString()).getAsJsonObject();
    }

    static String error(MockHttpServletResponse r) throws Exception {
        return json(r).get("error").getAsString();
    }

    static String description(MockHttpServletResponse r) throws Exception {
        return json(r).get("error_description").getAsString();
    }

    String page(IdentityData.Browser b) throws Exception {
        return mvc.perform(get("/admin/t/smalltech/connections").cookie(b.cookie()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    /** The LinkedIn authorize link on the connections page. */
    String authorizeUrl(IdentityData.Browser b) throws Exception {
        Matcher m = Pattern.compile("href=\"([^\"]*/oauth/v2/authorization[^\"]*)\"").matcher(page(b));
        assertThat(m.find()).isTrue();
        return m.group(1).replace("&amp;", "&");
    }

    String stateFromPage(IdentityData.Browser b) throws Exception {
        Matcher m = Pattern.compile("[?&]state=([^&]+)").matcher(authorizeUrl(b));
        assertThat(m.find()).isTrue();
        return URLDecoder.decode(m.group(1), StandardCharsets.UTF_8);
    }

    String callback(IdentityData.Browser b, String code, String state, String error) throws Exception {
        var req = get("/admin/connections/linkedin/callback").cookie(b.cookie());
        if (code != null) {
            req.param("code", code);
        }
        if (state != null) {
            req.param("state", state);
        }
        if (error != null) {
            req.param("error", error);
        }
        MockHttpServletResponse r = mvc.perform(req).andReturn().getResponse();
        return r.getStatus() == 303 ? r.getHeader("Location") : String.valueOf(r.getStatus());
    }

    String change(IdentityData.Browser b, String action, String... fields) throws Exception {
        var req = post("/admin/t/smalltech/connections").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .cookie(b.cookie()).param("_csrf", b.csrf()).param("action", action);
        for (int i = 0; i + 1 < fields.length; i += 2) {
            req.param(fields[i], fields[i + 1]);
        }
        MockHttpServletResponse r = mvc.perform(req).andReturn().getResponse();
        return r.getStatus() == 303 ? r.getHeader("Location") : String.valueOf(r.getStatus());
    }

    // ---- admin flow ----

    @Test
    void anAdminStoresTheAppConnectsThroughOAuthAndChoosesThePage(CapturedOutput out) throws Exception {
        assertThat(page(adminBrowser)).contains("<h2>LinkedIn</h2>").contains("Not connected")
                .contains("/admin/connections/linkedin/callback").contains("Save app");

        assertThat(change(adminBrowser, "linkedin-app", "linkedin_client_id", "", "linkedin_client_secret", "x"))
                .endsWith("?msg=linkedin-app-empty");
        assertThat(change(adminBrowser, "linkedin-app", "linkedin_client_id", "bad id!", "linkedin_client_secret",
                "x")).endsWith("?msg=linkedin-app-bad");
        assertThat(change(adminBrowser, "linkedin-app", "linkedin_client_id", FakeLinkedIn.CLIENT_ID,
                "linkedin_client_secret", FakeLinkedIn.CLIENT_SECRET)).endsWith("?msg=linkedin-app-saved");
        // The secret is never shown and is stored encrypted.
        String html = page(adminBrowser);
        assertThat(html).contains(FakeLinkedIn.CLIENT_ID).contains("Connect LinkedIn").contains("Replace app")
                .doesNotContain(FakeLinkedIn.CLIENT_SECRET);
        byte[] secret = jdbc.sql("SELECT client_secret_enc FROM linkedin_connection WHERE tenant = 'smalltech'")
                .query(byte[].class).single();
        assertThat(new String(secret, StandardCharsets.ISO_8859_1)).doesNotContain(FakeLinkedIn.CLIENT_SECRET);

        // The authorize link: the tenant's app, Zer0's callback, the page scopes, a state.
        String authorize = authorizeUrl(adminBrowser);
        assertThat(authorize).startsWith(LINKEDIN.base() + "/oauth/v2/authorization?response_type=code&client_id="
                + FakeLinkedIn.CLIENT_ID + "&redirect_uri=http%3A%2F%2Flocalhost")
                .contains("%2Fadmin%2Fconnections%2Flinkedin%2Fcallback")
                .contains("&scope=w_organization_social+r_organization_social+rw_organization_admin");
        String state = stateFromPage(adminBrowser);

        // State checks: missing, tampered, from another browser session, or a GitHub state.
        assertThat(callback(adminBrowser, FakeLinkedIn.CODE, null, null)).isEqualTo("400");
        assertThat(callback(adminBrowser, FakeLinkedIn.CODE, state + "x", null)).isEqualTo("400");
        IdentityData.Browser other = IdentityData.signIn(jdbc, admin);
        assertThat(callback(other, FakeLinkedIn.CODE, state, null)).isEqualTo("400");
        assertThat(LINKEDIN.issued.get()).isZero();

        // The person declined on LinkedIn.
        assertThat(callback(adminBrowser, null, state, "user_cancelled_authorize")).endsWith("?msg=linkedin-cancelled");
        // A code LinkedIn does not know.
        assertThat(callback(adminBrowser, "AQ-unknown", state, null)).endsWith("?msg=linkedin-rejected");
        assertThat(linkedin.find("smalltech").orElseThrow().connected()).isFalse();

        assertThat(callback(adminBrowser, FakeLinkedIn.CODE, state, null)).endsWith("?msg=linkedin-connected");
        assertThat(LINKEDIN.lastTokenForm).containsEntry("grant_type", "authorization_code")
                .containsEntry("client_id", FakeLinkedIn.CLIENT_ID)
                .containsEntry("client_secret", FakeLinkedIn.CLIENT_SECRET)
                .containsEntry("redirect_uri", "http://localhost:8090/admin/connections/linkedin/callback");
        byte[] access = jdbc.sql("SELECT access_token_enc FROM linkedin_connection WHERE tenant = 'smalltech'")
                .query(byte[].class).single();
        assertThat(new String(access, StandardCharsets.ISO_8859_1)).doesNotContain("AQV-access-1");

        // Two pages: the admin chooses; only pages LinkedIn lists can be chosen.
        html = page(adminBrowser);
        assertThat(html).contains("No page chosen yet").contains("<option value=\"1001\">smallTech</option>")
                .contains("<option value=\"1002\">smallTech Labs</option>").doesNotContain("AQV-access-1");
        assertThat(LINKEDIN.lastVersion).isEqualTo("202511");
        assertThat(change(adminBrowser, "linkedin-page", "organization", "9999")).endsWith("?msg=linkedin-page-unknown");
        assertThat(change(adminBrowser, "linkedin-page", "organization", "1002")).endsWith("?msg=linkedin-page-chosen");
        LinkedInConnections.Connection c = linkedin.find("smalltech").orElseThrow();
        assertThat(c.organizationUrn()).isEqualTo("urn:li:organization:1002");
        assertThat(c.organizationName()).isEqualTo("smallTech Labs");
        assertThat(page(adminBrowser)).contains("Posting as <b>smallTech Labs</b>")
                .contains("<option value=\"1002\" selected>").contains("Access lasts until");

        assertThat(change(adminBrowser, "linkedin-remove")).endsWith("?msg=linkedin-removed");
        assertThat(linkedin.find("smalltech")).isEmpty();
        assertThat(out.getOut())
                .contains("connection_change tenant=smalltech provider=linkedin before=none after=linkedin-app@"
                        + FakeLinkedIn.CLIENT_ID)
                .contains("provider=linkedin before=linkedin-app@" + FakeLinkedIn.CLIENT_ID + " after=linkedin@no-page")
                .contains("before=linkedin@no-page after=linkedin@urn:li:organization:1002")
                .contains("before=linkedin@urn:li:organization:1002 after=none")
                .doesNotContain(FakeLinkedIn.CLIENT_SECRET).doesNotContain("AQV-access-1");
    }

    @Test
    void aSinglePageIsChosenAtOnce() throws Exception {
        LINKEDIN.pages.remove("1002");
        linkedin.saveApp("smalltech", FakeLinkedIn.CLIENT_ID, FakeLinkedIn.CLIENT_SECRET, admin);
        assertThat(callback(adminBrowser, FakeLinkedIn.CODE, stateFromPage(adminBrowser), null))
                .endsWith("?msg=linkedin-connected-page");
        assertThat(linkedin.find("smalltech").orElseThrow().organizationUrn()).isEqualTo("urn:li:organization:1001");
    }

    @Test
    void replacingTheAppDropsTheConnection() throws Exception {
        connected();
        assertThat(change(adminBrowser, "linkedin-app", "linkedin_client_id", FakeLinkedIn.CLIENT_ID,
                "linkedin_client_secret", FakeLinkedIn.CLIENT_SECRET)).endsWith("?msg=linkedin-app-saved");
        LinkedInConnections.Connection c = linkedin.find("smalltech").orElseThrow();
        assertThat(c.connected()).isFalse();
        assertThat(c.organizationUrn()).isNull();
    }

    @Test
    void membersCannotSeeOrChangeTheLinkedInConnection() throws Exception {
        IdentityData.Browser m = IdentityData.signIn(jdbc, ana);
        assertThat(mvc.perform(get("/admin/t/smalltech/connections").cookie(m.cookie())).andReturn().getResponse()
                .getStatus()).isEqualTo(403);
        assertThat(change(m, "linkedin-app", "linkedin_client_id", FakeLinkedIn.CLIENT_ID, "linkedin_client_secret",
                FakeLinkedIn.CLIENT_SECRET)).isEqualTo("403");
        assertThat(linkedin.find("smalltech")).isEmpty();
    }

    // ---- lending ----

    @Test
    void anEditorBorrowsThePageTokenThroughAnEnabledLink(CapturedOutput out) throws Exception {
        connected();
        link(true, "linkedin:post linkedin:read");
        MockHttpServletResponse r = borrow(ana, "linkedin:post linkedin:read");
        assertThat(r.getStatus()).isEqualTo(200);
        JsonObject b = json(r);
        assertThat(b.keySet()).containsExactly("access_token", "issued_token_type", "token_type", "expires_in", "scope",
                "organization_urn", "organization_name");
        assertThat(b.get("access_token").getAsString()).isEqualTo("AQV-access-1");
        assertThat(b.get("issued_token_type").getAsString()).isEqualTo(TokenExchange.TYPE_ACCESS_TOKEN);
        assertThat(b.get("token_type").getAsString()).isEqualTo("Bearer");
        assertThat(b.get("expires_in").getAsLong()).isEqualTo(3600L);
        assertThat(b.get("scope").getAsString()).isEqualTo("linkedin:post linkedin:read");
        assertThat(b.get("organization_urn").getAsString()).isEqualTo("urn:li:organization:1001");
        assertThat(b.get("organization_name").getAsString()).isEqualTo("smallTech");
        assertThat(out.getOut()).contains("token_exchange client=content0").contains("audience=linkedin")
                .contains("decision=allow reason=linkedin_token").doesNotContain("AQV-access-1");

        // Less than the lease left on LinkedIn's token: expires_in is what is left.
        accessExpiresIn("20 minutes");
        long left = json(borrow(ana, "linkedin:read")).get("expires_in").getAsLong();
        assertThat(left).isBetween(1100L, 1200L);
    }

    @Test
    void aViewerMayReadButNotPost() throws Exception {
        connected();
        link(true, "linkedin:post linkedin:read");
        assertThat(borrow(vic, "linkedin:read").getStatus()).isEqualTo(200);
        MockHttpServletResponse post = borrow(vic, "linkedin:post");
        assertThat(error(post)).isEqualTo("invalid_scope");
        assertThat(description(post)).isEqualTo(
                "vic@smalltech.in can only read on LinkedIn: posting needs the editor role on content0.");
    }

    @Test
    void refusedWithoutAnEnabledLinkOrAnAllowedScope() throws Exception {
        connected();
        link(true, "linkedin:read");
        MockHttpServletResponse scope = borrow(ana, "linkedin:post");
        assertThat(error(scope)).isEqualTo("invalid_scope");
        assertThat(description(scope)).isEqualTo("Scope linkedin:post is not allowed for content0 → linkedin.");
        assertThat(error(borrow(ana, "linkedin:admin"))).isEqualTo("invalid_scope");

        link(false, "linkedin:post linkedin:read");
        MockHttpServletResponse disabled = borrow(ana, "linkedin:read");
        assertThat(error(disabled)).isEqualTo("invalid_target");
        assertThat(description(disabled)).contains("content0 is not allowed to use LinkedIn");

        jdbc.sql("DELETE FROM agent_link").update();
        assertThat(error(borrow(ana, "linkedin:read"))).isEqualTo("invalid_target");

        jdbc.sql("DELETE FROM agent_role WHERE user_id = ? AND agent = 'content0'").param(ana).update();
        link(true, "linkedin:post linkedin:read");
        MockHttpServletResponse noRole = borrow(ana, "linkedin:read");
        assertThat(error(noRole)).isEqualTo("invalid_grant");
        assertThat(description(noRole)).contains("has no access to content0");
    }

    @Test
    void notConnectedNoPageAndExpiredAreInvalidTarget() throws Exception {
        link(true, "linkedin:post linkedin:read");
        MockHttpServletResponse none = borrow(ana, "linkedin:read");
        assertThat(error(none)).isEqualTo("invalid_target");
        assertThat(description(none)).startsWith("LinkedIn is not connected for smalltech.")
                .contains("/admin/t/smalltech/connections");

        // An app alone is not a connection.
        linkedin.saveApp("smalltech", FakeLinkedIn.CLIENT_ID, FakeLinkedIn.CLIENT_SECRET, admin);
        assertThat(description(borrow(ana, "linkedin:read"))).startsWith("LinkedIn is not connected for smalltech.");

        callback(adminBrowser, FakeLinkedIn.CODE, stateFromPage(adminBrowser), null);
        MockHttpServletResponse noPage = borrow(ana, "linkedin:read");
        assertThat(error(noPage)).isEqualTo("invalid_target");
        assertThat(description(noPage)).startsWith("No LinkedIn page is chosen for smalltech.");

        linkedin.choose("smalltech", "1001", admin);
        accessExpiresIn("-1 minute");
        MockHttpServletResponse expired = borrow(ana, "linkedin:read");
        assertThat(error(expired)).isEqualTo("invalid_target");
        assertThat(description(expired)).startsWith("The LinkedIn connection expired; reconnect it in Zer0");
    }

    @Test
    void linkedinIsOnlyAnAccessTokenAudience() throws Exception {
        connected();
        link(true, "linkedin:read");
        String identity = tokens.forAgentCall("content0", directory.user(ana).orElseThrow(), "smalltech", "viewer",
                "U0SLACK");
        MockHttpServletResponse r = mvc.perform(post("/oauth2/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).header("Authorization", basic())
                .param("grant_type", TokenExchange.GRANT_TYPE).param("subject_token", identity)
                .param("subject_token_type", TokenExchange.TYPE_JWT).param("audience", "linkedin")
                .param("scope", "linkedin:read")).andReturn().getResponse();
        assertThat(error(r)).isEqualTo("invalid_request");
    }

    // ---- refresh and expiry ----

    @Test
    void aTokenNearExpiryIsRefreshedWhenLinkedInIssuedARefreshToken(CapturedOutput out) throws Exception {
        LINKEDIN.issueRefresh.set(true);
        connected();
        link(true, "linkedin:post");
        assertThat(page(adminBrowser)).contains("Zer0 renews access by itself until");
        // Far from expiry: no refresh.
        assertThat(json(borrow(ana, "linkedin:post")).get("access_token").getAsString()).isEqualTo("AQV-access-1");
        assertThat(LINKEDIN.refreshCalls.get()).isZero();

        accessExpiresIn("2 hours");
        JsonObject b = json(borrow(ana, "linkedin:post"));
        assertThat(b.get("access_token").getAsString()).isEqualTo("AQV-access-2");
        assertThat(LINKEDIN.refreshCalls.get()).isEqualTo(1);
        assertThat(LINKEDIN.lastTokenForm).containsEntry("grant_type", "refresh_token")
                .containsEntry("refresh_token", "AQX-refresh-1").containsEntry("client_id", FakeLinkedIn.CLIENT_ID)
                .containsEntry("client_secret", FakeLinkedIn.CLIENT_SECRET);
        // Stored: the next lend uses the new token without refreshing.
        assertThat(json(borrow(ana, "linkedin:post")).get("access_token").getAsString()).isEqualTo("AQV-access-2");
        assertThat(LINKEDIN.refreshCalls.get()).isEqualTo(1);
        assertThat(out.getOut()).contains("linkedin_refresh tenant=smalltech decision=allow")
                .doesNotContain("AQX-refresh-1");

        // LinkedIn down while the token is due but still valid: the current token is lent.
        accessExpiresIn("2 hours");
        LINKEDIN.down.set(true);
        assertThat(borrow(ana, "linkedin:post").getStatus()).isEqualTo(200);
        // ... but once it has expired: temporarily_unavailable.
        accessExpiresIn("-1 minute");
        assertThat(error(borrow(ana, "linkedin:post"))).isEqualTo("temporarily_unavailable");
        LINKEDIN.down.set(false);

        // LinkedIn refuses the refresh token: the still-valid token is lent and the dead refresh token forgotten.
        accessExpiresIn("2 hours");
        LINKEDIN.refreshRejected.set(true);
        assertThat(json(borrow(ana, "linkedin:post")).get("access_token").getAsString()).isEqualTo("AQV-access-2");
        assertThat(linkedin.find("smalltech").orElseThrow().hasRefresh()).isFalse();
        assertThat(page(adminBrowser)).contains("Reconnect before");
    }

    @Test
    void withoutARefreshTokenTheAdminIsWarnedBeforeTheConnectionEnds() throws Exception {
        connected();
        link(true, "linkedin:post");
        assertThat(linkedin.find("smalltech").orElseThrow().hasRefresh()).isFalse();
        // 60 days from LinkedIn: no warning yet.
        assertThat(page(adminBrowser)).contains("Access lasts until").doesNotContain("Reconnect before")
                .doesNotContain("Expired");

        accessExpiresIn("3 days");
        String warned = page(adminBrowser);
        assertThat(warned).containsPattern("Reconnect before \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2} UTC");
        // Still lent, and nothing tried to refresh.
        assertThat(borrow(ana, "linkedin:post").getStatus()).isEqualTo(200);
        assertThat(LINKEDIN.refreshCalls.get()).isZero();

        accessExpiresIn("-1 hour");
        assertThat(page(adminBrowser)).contains("Expired — reconnect").contains("Reconnect LinkedIn");
        assertThat(description(borrow(ana, "linkedin:post")))
                .startsWith("The LinkedIn connection expired; reconnect it in Zer0");

        // Reconnecting brings it back.
        LINKEDIN.codes.add("AQcode-again");
        assertThat(callback(adminBrowser, "AQcode-again", stateFromPage(adminBrowser), null))
                .endsWith("?msg=linkedin-connected");
        linkedin.choose("smalltech", "1001", admin);
        assertThat(borrow(ana, "linkedin:post").getStatus()).isEqualTo(200);
    }

    // ---- background jobs and tenants ----

    @Test
    void aScheduledJobPublishesAsSomeoneWithTheEditorRole(CapturedOutput out) throws Exception {
        connected();
        link(true, "linkedin:post linkedin:read");
        MockHttpServletResponse r = borrowInBackground("Ana@smalltech.in", "linkedin:post");
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(json(r).get("organization_urn").getAsString()).isEqualTo("urn:li:organization:1001");
        assertThat(out.getOut()).contains("reason=linkedin_token_background");

        assertThat(error(borrowInBackground("vic@smalltech.in", "linkedin:post"))).isEqualTo("invalid_scope");
        assertThat(borrowInBackground("vic@smalltech.in", "linkedin:read").getStatus()).isEqualTo(200);
        assertThat(error(borrowInBackground("nobody@smalltech.in", "linkedin:read"))).isEqualTo("invalid_grant");
    }

    @Test
    void anotherTenantNeverGetsThisTenantsLinkedIn() throws Exception {
        connected();
        link(true, "linkedin:post linkedin:read");
        IdentityData.tenant(jdbc, "acme", "Acme");
        String eve = IdentityData.user(jdbc, "eve@acme.test");
        IdentityData.member(jdbc, "acme", eve, "admin");
        IdentityData.role(jdbc, "acme", eve, "content0", "editor");
        link("acme", true, "linkedin:post linkedin:read");

        MockHttpServletResponse r = borrow(eve, "acme", "linkedin:post");
        assertThat(error(r)).isEqualTo("invalid_target");
        assertThat(description(r)).startsWith("LinkedIn is not connected for acme.");
        assertThat(r.getContentAsString()).doesNotContain("AQV-access").doesNotContain("urn:li:organization");

        // Acme's admin cannot reach smalltech's connection page or finish its OAuth round trip.
        IdentityData.Browser eveBrowser = IdentityData.signIn(jdbc, eve);
        assertThat(mvc.perform(get("/admin/t/smalltech/connections").cookie(eveBrowser.cookie())).andReturn()
                .getResponse().getStatus()).isEqualTo(403);
        assertThat(change(eveBrowser, "linkedin-remove")).isEqualTo("403");
        assertThat(callback(eveBrowser, FakeLinkedIn.CODE, stateFromPage(adminBrowser), null)).isEqualTo("400");
        assertThat(linkedin.find("smalltech")).isPresent();
    }

    @Test
    void theAgentLinksPageOffersLinkedInAsATargetForContent0() throws Exception {
        String html = mvc.perform(get("/admin/t/smalltech/agent-links").cookie(adminBrowser.cookie()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("<option value=\"linkedin\"").contains("linkedin: linkedin:post linkedin:read");
    }
}
