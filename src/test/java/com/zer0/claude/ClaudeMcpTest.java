package com.zer0.claude;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.identity.IdentityTokens;
import com.zer0.identity.Secrets;
import com.zer0.support.FakeMcpServer;
import com.zer0.support.IdentityData;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 * SMA-225: Claude signs in to Zer0 (discovery, dynamic registration, PKCE, consent, refresh rotation) and uses
 * {@code /mcp} as a gateway to the agents the person has roles for, each call carrying their X-Zer0-Identity.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ClaudeMcpTest {

    static final String CALLBACK = "https://claude.ai/api/mcp/auth_callback";
    static final FakeMcpServer tools0;
    static final FakeMcpServer sales0;

    static {
        try {
            tools0 = new FakeMcpServer();
            sales0 = new FakeMcpServer();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        tools0.close();
        sales0.close();
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry r) {
        r.add("zer0.mcp.servers", () -> "tools0=" + tools0.url() + ",sales0=" + sales0.url());
        r.add("ZER0_MCP_TOKEN_TOOLS0", () -> "t0-mcp");
        r.add("ZER0_MCP_TOKEN_SALES0", () -> "s0-mcp");
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    IdentityTokens tokens;

    @Autowired
    ClaudeAccess access;

    String ana;
    IdentityData.Browser browser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        ana = IdentityData.user(jdbc, "ana@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "tools0", "editor");
        browser = IdentityData.signIn(jdbc, ana);
        access.setEnabled("smalltech", true);
        tools0.calls.clear();
        sales0.calls.clear();
    }

    static JsonObject json(MockHttpServletResponse r) throws Exception {
        return JsonParser.parseString(r.getContentAsString()).getAsJsonObject();
    }

    static Map<String, String> query(String location) {
        Map<String, String> out = new HashMap<>();
        String q = URI.create(location).getRawQuery();
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            out.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    String register() throws Exception {
        MockHttpServletResponse r = mvc.perform(post("/oauth2/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"Claude\",\"redirect_uris\":[\"" + CALLBACK + "\"],"
                        + "\"token_endpoint_auth_method\":\"none\",\"grant_types\":[\"authorization_code\","
                        + "\"refresh_token\"]}")).andReturn().getResponse();
        assertThat(r.getStatus()).isEqualTo(201);
        return json(r).get("client_id").getAsString();
    }

    /** The whole sign-in as Claude does it; returns the token response. */
    JsonObject signIn(String clientId) throws Exception {
        String verifier = Secrets.token(40);
        var authorize = get("/oauth2/authorize").param("response_type", "code").param("client_id", clientId)
                .param("redirect_uri", CALLBACK).param("code_challenge", Secrets.s256(verifier))
                .param("code_challenge_method", "S256").param("state", "st1").param("resource", access.resource())
                .cookie(browser.cookie());
        MockHttpServletResponse consent = mvc.perform(authorize).andReturn().getResponse();
        assertThat(consent.getStatus()).isEqualTo(200);
        assertThat(consent.getContentAsString()).contains("wants to use Zer0 as you").contains("smalltech");
        String html = consent.getContentAsString();
        int at = html.indexOf("/oauth2/authorize?");
        String allow = html.substring(at, html.indexOf('"', at)).replace("&amp;", "&");
        MockHttpServletResponse redirect = mvc.perform(get(URI.create(allow)).cookie(browser.cookie())).andReturn()
                .getResponse();
        assertThat(redirect.getStatus()).isEqualTo(302);
        assertThat(redirect.getHeader("Location")).startsWith(CALLBACK + "?code=");
        Map<String, String> back = query(redirect.getHeader("Location"));
        assertThat(back).containsEntry("state", "st1");
        MockHttpServletResponse token = mvc.perform(post("/oauth2/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("grant_type", "authorization_code")
                .param("client_id", clientId).param("code", back.get("code")).param("redirect_uri", CALLBACK)
                .param("code_verifier", verifier).param("resource", access.resource())).andReturn().getResponse();
        assertThat(token.getStatus()).isEqualTo(200);
        return json(token);
    }

    MockHttpServletResponse rpc(String accessToken, String method, String params) throws Exception {
        var req = post("/mcp").contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON,
                MediaType.TEXT_EVENT_STREAM).content("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"" + method
                        + "\",\"params\":" + params + "}");
        if (accessToken != null) {
            req.header("Authorization", "Bearer " + accessToken);
        }
        return mvc.perform(req).andReturn().getResponse();
    }

    @Test
    void discoveryPointsClaudeAtZer0sSignIn() throws Exception {
        MockHttpServletResponse unauth = rpc(null, "initialize", "{}");
        assertThat(unauth.getStatus()).isEqualTo(401);
        assertThat(unauth.getHeader("WWW-Authenticate"))
                .contains("resource_metadata=\"" + tokens.issuer() + "/.well-known/oauth-protected-resource/mcp\"");
        JsonObject prm = json(mvc.perform(get("/.well-known/oauth-protected-resource/mcp")).andReturn().getResponse());
        assertThat(prm.get("resource").getAsString()).isEqualTo(tokens.issuer() + "/mcp");
        assertThat(prm.getAsJsonArray("authorization_servers").get(0).getAsString()).isEqualTo(tokens.issuer());
        JsonObject as = json(mvc.perform(get("/.well-known/oauth-authorization-server")).andReturn().getResponse());
        assertThat(as.get("registration_endpoint").getAsString()).isEqualTo(tokens.issuer() + "/oauth2/register");
        assertThat(as.getAsJsonArray("code_challenge_methods_supported").toString()).contains("S256");
        assertThat(as.getAsJsonArray("token_endpoint_auth_methods_supported").toString()).contains("none");
    }

    @Test
    void registrationTakesOnlyClaudeOrLoopbackReturnAddresses() throws Exception {
        register();
        MockHttpServletResponse loopback = mvc.perform(post("/oauth2/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"Claude Code\",\"redirect_uris\":[\"http://localhost:53121/callback\"]}"))
                .andReturn().getResponse();
        assertThat(loopback.getStatus()).isEqualTo(201);
        MockHttpServletResponse evil = mvc.perform(post("/oauth2/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"redirect_uris\":[\"https://evil.example/cb\"]}")).andReturn().getResponse();
        assertThat(evil.getStatus()).isEqualTo(400);
        assertThat(json(evil).get("error").getAsString()).isEqualTo("invalid_redirect_uri");
        // A client asking for a secret is still registered, as a public client.
        MockHttpServletResponse confidential = mvc.perform(post("/oauth2/register")
                .contentType(MediaType.APPLICATION_JSON).content("{\"redirect_uris\":[\"https://claude.ai/api/"
                        + "organizations/x/mcp/callback\"],\"token_endpoint_auth_method\":\"client_secret_post\"}"))
                .andReturn().getResponse();
        assertThat(confidential.getStatus()).isEqualTo(201);
        assertThat(json(confidential).get("token_endpoint_auth_method").getAsString()).isEqualTo("none");
        assertThat(json(confidential).has("client_secret")).isFalse();
        MockHttpServletResponse lookalike = mvc.perform(post("/oauth2/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"redirect_uris\":[\"https://claude.ai.evil.example/cb\"]}")).andReturn().getResponse();
        assertThat(lookalike.getStatus()).isEqualTo(400);
    }

    @Test
    void signInListsOnlyTheAgentsThePersonHasRolesForAndCallsAsThem() throws Exception {
        String clientId = register();
        JsonObject t = signIn(clientId);
        String accessToken = t.get("access_token").getAsString();
        assertThat(t.get("refresh_token").getAsString()).isNotBlank();
        assertThat(t.get("expires_in").getAsLong()).isEqualTo(3600);

        JsonObject init = json(rpc(accessToken, "initialize", "{\"protocolVersion\":\"2025-06-18\"}"));
        assertThat(init.getAsJsonObject("result").get("protocolVersion").getAsString()).isEqualTo("2025-06-18");
        assertThat(mvc.perform(post("/mcp").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + accessToken)
                .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")).andReturn().getResponse()
                .getStatus()).isEqualTo(202);

        JsonArray tools = json(rpc(accessToken, "tools/list", "{}")).getAsJsonObject("result").getAsJsonArray("tools");
        List<String> names = tools.asList().stream().map(e -> e.getAsJsonObject().get("name").getAsString()).toList();
        assertThat(names).contains("tools0__ask_docs", "tools0__linear_create_issue")
                .noneMatch(n -> n.startsWith("sales0__")).doesNotContain("tools0__record_feedback");
        JsonObject askDocs = find(tools, "tools0__ask_docs");
        assertThat(askDocs.getAsJsonObject("inputSchema").getAsJsonObject("properties").has("audience")).isFalse();
        JsonObject create = find(tools, "tools0__linear_create_issue");
        assertThat(create.getAsJsonObject("annotations").get("readOnlyHint").getAsBoolean()).isFalse();

        JsonObject call = json(rpc(accessToken, "tools/call",
                "{\"name\":\"tools0__ask_docs\",\"arguments\":{\"question\":\"what is zer0?\"}}"));
        assertThat(call.getAsJsonObject("result").get("isError").getAsBoolean()).isFalse();
        assertThat(tools0.calls).hasSize(1);
        FakeMcpServer.Call c = tools0.calls.get(0);
        assertThat(c.identity()).isNotBlank();
        var claims = tokens.verifyOwn(c.identity()).orElseThrow();
        assertThat(claims.getSubject()).isEqualTo(ana);
        assertThat(claims.getStringClaim("tenant")).isEqualTo("smalltech");
        assertThat(claims.getStringListClaim("roles")).containsExactly("editor");
        assertThat(c.arguments().getAsJsonObject("audience").toString()).contains("zer0:" + ana)
                .contains("ana@smalltech.in");

        JsonObject other = json(rpc(accessToken, "tools/call", "{\"name\":\"sales0__ask_docs\",\"arguments\":{}}"));
        assertThat(other.getAsJsonObject("error").get("message").getAsString()).contains("Unknown tool");
        assertThat(sales0.calls).isEmpty();
    }

    static JsonObject find(JsonArray tools, String name) {
        for (JsonElement e : tools) {
            if (e.getAsJsonObject().get("name").getAsString().equals(name)) {
                return e.getAsJsonObject();
            }
        }
        throw new AssertionError(name);
    }

    @Test
    void refreshRotatesAndRevokingStopsEverything() throws Exception {
        String clientId = register();
        JsonObject t = signIn(clientId);
        String refresh = t.get("refresh_token").getAsString();
        MockHttpServletResponse r = mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "refresh_token").param("client_id", clientId).param("refresh_token", refresh))
                .andReturn().getResponse();
        assertThat(r.getStatus()).isEqualTo(200);
        String access2 = json(r).get("access_token").getAsString();
        assertThat(json(r).get("refresh_token").getAsString()).isNotEqualTo(refresh);
        // The old refresh token is used up.
        assertThat(mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "refresh_token").param("client_id", clientId).param("refresh_token", refresh))
                .andReturn().getResponse().getStatus()).isEqualTo(400);
        assertThat(rpc(access2, "ping", "{}").getStatus()).isEqualTo(200);

        String grant = access.grants(ana).get(0).id();
        assertThat(mvc.perform(get("/me").cookie(browser.cookie())).andReturn().getResponse().getContentAsString())
                .contains("Disconnect").contains("Claude");
        assertThat(mvc.perform(post("/me/claude/disconnect").cookie(browser.cookie()).param("grant", grant)
                .param("_csrf", browser.csrf())).andReturn().getResponse().getStatus()).isEqualTo(303);
        assertThat(rpc(access2, "ping", "{}").getStatus()).isEqualTo(401);
    }

    @Test
    void anOrganisationThatHasNotTurnedClaudeOnGetsNoCodeAndNoCalls() throws Exception {
        String clientId = register();
        JsonObject t = signIn(clientId);
        access.setEnabled("smalltech", false);
        JsonObject refused = json(rpc(t.get("access_token").getAsString(), "tools/list", "{}"));
        assertThat(refused.getAsJsonObject("error").get("message").getAsString()).contains("turned off");
        MockHttpServletResponse page = mvc.perform(get("/oauth2/authorize").param("response_type", "code")
                .param("client_id", clientId).param("redirect_uri", CALLBACK)
                .param("code_challenge", Secrets.s256(Secrets.token(40))).param("code_challenge_method", "S256")
                .cookie(browser.cookie())).andReturn().getResponse();
        assertThat(page.getStatus()).isEqualTo(403);
        assertThat(page.getContentAsString()).contains("turned off");
    }

    @Test
    void consentCannotBeForgedAndAForeignReturnAddressIsNeverUsed() throws Exception {
        String clientId = register();
        MockHttpServletResponse forged = mvc.perform(get("/oauth2/authorize").param("response_type", "code")
                .param("client_id", clientId).param("redirect_uri", CALLBACK)
                .param("code_challenge", Secrets.s256(Secrets.token(40))).param("code_challenge_method", "S256")
                .param("consent", "forged").cookie(browser.cookie())).andReturn().getResponse();
        assertThat(forged.getStatus()).isEqualTo(200);
        assertThat(forged.getContentAsString()).contains("wants to use Zer0");
        MockHttpServletResponse foreign = mvc.perform(get("/oauth2/authorize").param("response_type", "code")
                .param("client_id", clientId).param("redirect_uri", "https://evil.example/cb")
                .param("code_challenge", Secrets.s256(Secrets.token(40))).param("code_challenge_method", "S256")
                .cookie(browser.cookie())).andReturn().getResponse();
        assertThat(foreign.getStatus()).isEqualTo(400);
    }

    @Test
    void anAdminTurnsClaudeOnAndOff() throws Exception {
        access.setEnabled("smalltech", false);
        String admin = IdentityData.user(jdbc, "admin@smalltech.in");
        IdentityData.member(jdbc, "smalltech", admin, "admin");
        IdentityData.Browser b = IdentityData.signIn(jdbc, admin);
        assertThat(mvc.perform(get("/admin/t/smalltech").cookie(b.cookie())).andReturn().getResponse()
                .getContentAsString()).contains("Using Zer0 from Claude is <b>off</b>");
        mvc.perform(post("/admin/t/smalltech/claude").cookie(b.cookie()).param("_csrf", b.csrf())
                .param("enabled", "true"));
        assertThat(access.enabled("smalltech")).isTrue();
        // A member who is not an admin cannot.
        mvc.perform(post("/admin/t/smalltech/claude").cookie(browser.cookie()).param("_csrf", browser.csrf())
                .param("enabled", "false"));
        assertThat(access.enabled("smalltech")).isTrue();
    }
}
