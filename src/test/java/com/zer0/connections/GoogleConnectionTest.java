package com.zer0.connections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.identity.AgentLinks;
import com.zer0.identity.Directory;
import com.zer0.identity.IdentityTokens;
import com.zer0.identity.OidcClients;
import com.zer0.identity.TokenExchange;
import com.zer0.support.FakeGoogle;
import com.zer0.support.IdentityData;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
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
 * SMA-190: a person connects Google on /me (only their own account, only the scopes their organisation's agent links
 * use), Zer0 keeps the refresh token encrypted, and an agent borrows a narrowed access token through the token
 * exchange (audience google), with the link, role and connection checked on every call.
 */
@SpringBootTest(properties = {
        "zer0.identity.oidc-clients=tools0=https://tools0.example/auth/zer0/callback",
        "zer0.mcp.servers=tools0=http://127.0.0.1:1/mcp",
        "ZER0_OIDC_SECRET_TOOLS0=" + GoogleConnectionTest.TOOLS0_SECRET})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class GoogleConnectionTest {

    static final String TOOLS0_SECRET = "t0-oidc-secret-1234567890-abcdefghijklmn";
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
        r.add("zer0.identity.google.authorization-uri", () -> GOOGLE.base() + "/auth");
        r.add("zer0.identity.google.token-uri", () -> GOOGLE.base() + "/token");
        r.add("zer0.identity.google.jwks-uri", () -> GOOGLE.base() + "/jwks");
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
    AgentLinks links;

    @Autowired
    GoogleConnections connections;

    String ana;
    Directory.AppUser anaUser;
    IdentityData.Browser browser;
    final FakeGoogle.Person anaAtGoogle = new FakeGoogle.Person("g-ana", "ana@smalltech.in", true, "Ana",
            "smalltech.in");

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        clients.syncFromEnvironment();
        ana = IdentityData.user(jdbc, "ana@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "tools0", "editor");
        anaUser = directory.user(ana).orElseThrow();
        browser = IdentityData.signIn(jdbc, ana);
        GOOGLE.tokenRequests.clear();
        GOOGLE.revoked.clear();
        link(true, "google:gmail.read google:drive");
    }

    void link(boolean enabled, String scopes) {
        jdbc.sql("DELETE FROM agent_link").update();
        jdbc.sql("INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled) VALUES (?, ?, ?, ?, ?)")
                .param("smalltech").param("tools0").param("google").param(scopes).param(enabled).update();
    }

    record Started(Map<String, String> query, Cookie login) {}

    Started startConnect() throws Exception {
        MockHttpServletResponse r = mvc.perform(get("/me/google/connect").param("tenant", "smalltech")
                .cookie(browser.cookie())).andReturn().getResponse();
        assertThat(r.getStatus()).isEqualTo(302);
        String location = r.getHeader("Location");
        assertThat(location).startsWith(GOOGLE.base() + "/auth?");
        Map<String, String> q = new HashMap<>();
        for (String pair : URI.create(location).getRawQuery().split("&")) {
            int eq = pair.indexOf('=');
            q.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return new Started(q, r.getCookie("__Host-zer0_login"));
    }

    MockHttpServletResponse finish(Started s, String code) throws Exception {
        return mvc.perform(get("/auth/google/callback").param("state", s.query().get("state")).param("code", code)
                .cookie(s.login(), browser.cookie())).andReturn().getResponse();
    }

    void connect() throws Exception {
        Started s = startConnect();
        GOOGLE.willConnect("c-ana", anaAtGoogle, s.query().get("nonce"), "rt-ana", GMAIL_READ + " " + DRIVE);
        assertThat(finish(s, "c-ana").getHeader("Location")).isEqualTo("/me#google");
    }

    /** Borrows as Ana with this role on tools0 (the exchange reads roles from the directory, not the token). */
    MockHttpServletResponse borrow(String role, String scope) throws Exception {
        jdbc.sql("UPDATE agent_role SET role = ? WHERE user_id = ? AND agent = 'tools0'").param(role).param(ana)
                .update();
        String identity = tokens.forAgentCall("tools0", anaUser, "smalltech", role, "U0SLACK");
        String basic = "Basic " + Base64.getEncoder().encodeToString(("tools0:" + TOOLS0_SECRET)
                .getBytes(StandardCharsets.UTF_8));
        return mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", identity).param("subject_token_type", TokenExchange.TYPE_JWT)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", "google")
                .param("scope", scope)).andReturn().getResponse();
    }

    static JsonObject json(MockHttpServletResponse r) throws Exception {
        return JsonParser.parseString(r.getContentAsString()).getAsJsonObject();
    }

    String me() throws Exception {
        return mvc.perform(get("/me").cookie(browser.cookie())).andReturn().getResponse().getContentAsString();
    }

    @Test
    void connectAsksForTheLinkedScopesOfflineAndStoresTheTokenEncrypted() throws Exception {
        assertThat(me()).contains("<h2 id=\"google\">Google</h2>").contains("Connect Google")
                .contains("read your Gmail").contains("change files in your Drive");
        assertThat(links.offeredScopes()).containsKey("google");

        Started s = startConnect();
        assertThat(s.query()).containsEntry("access_type", "offline").containsEntry("prompt", "consent")
                .containsEntry("include_granted_scopes", "true").containsEntry("login_hint", "ana@smalltech.in")
                .containsEntry("scope", "openid email " + GMAIL_READ + " " + DRIVE)
                .containsEntry("redirect_uri", "http://localhost:8090/auth/google/callback");
        GOOGLE.willConnect("c-ana", anaAtGoogle, s.query().get("nonce"), "rt-ana", GMAIL_READ + " " + DRIVE);
        assertThat(finish(s, "c-ana").getHeader("Location")).isEqualTo("/me#google");

        byte[] stored = jdbc.sql("SELECT refresh_enc FROM google_connection WHERE user_id = ?").param(ana)
                .query(byte[].class).single();
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("rt-ana");
        assertThat(connections.find("smalltech", ana)).get().satisfies(c -> {
            assertThat(c.googleEmail()).isEqualTo("ana@smalltech.in");
            assertThat(c.zer0Scopes()).containsExactly("google:gmail.read", "google:drive");
        });
        // The session is still Ana's: connecting is not a sign-in.
        assertThat(me()).contains("Signed in as <b>ana@smalltech.in</b>").contains("Disconnect")
                .doesNotContain("Allow more");
    }

    @Test
    void anAgentBorrowsATokenNarrowedToTheGrantedScopes(CapturedOutput out) throws Exception {
        connect();
        MockHttpServletResponse r = borrow("viewer", "google:gmail.read");
        assertThat(r.getStatus()).isEqualTo(200);
        JsonObject b = json(r);
        assertThat(b.get("access_token").getAsString()).startsWith("ya29.lent-");
        assertThat(b.get("token_type").getAsString()).isEqualTo("Bearer");
        assertThat(b.get("google_email").getAsString()).isEqualTo("ana@smalltech.in");
        assertThat(b.get("scope").getAsString()).isEqualTo("google:gmail.read");
        Map<String, String> refresh = GOOGLE.tokenRequests.get(GOOGLE.tokenRequests.size() - 1);
        assertThat(refresh).containsEntry("grant_type", "refresh_token").containsEntry("refresh_token", "rt-ana")
                .containsEntry("scope", GMAIL_READ);
        assertThat(out.getOut()).contains("decision=allow reason=google_token")
                .doesNotContain(b.get("access_token").getAsString()).doesNotContain("rt-ana");
    }

    @Test
    void changingScopesNeedEditorAndEveryScopeMustBeOnTheLink() throws Exception {
        connect();
        assertThat(json(borrow("viewer", "google:drive")).get("error_description").getAsString())
                .contains("changes need the editor role on tools0");
        assertThat(borrow("editor", "google:drive").getStatus()).isEqualTo(200);
        assertThat(json(borrow("editor", "google:gmail.compose")).get("error").getAsString())
                .isEqualTo("invalid_scope");
        link(false, "google:gmail.read");
        assertThat(json(borrow("editor", "google:gmail.read")).get("error_description").getAsString())
                .contains("enable the agent link tools0 → google");
    }

    @Test
    void scopesAddedToTheLinkLaterNeedTheConnectionAgain() throws Exception {
        connect();
        link(true, "google:gmail.read google:drive google:calendar.read");
        assertThat(json(borrow("editor", "google:calendar.read")).get("error_description").getAsString())
                .contains("Connect Google again at http://localhost:8090/me");
        assertThat(me()).contains("Allow more").contains("agents now also want to read your Calendar");
    }

    @Test
    void withoutAConnectionTheAgentIsToldWhereToConnect() throws Exception {
        assertThat(json(borrow("editor", "google:gmail.read")).get("error_description").getAsString())
                .isEqualTo("Google is not connected for you in smalltech. Connect it at http://localhost:8090/me.");
    }

    @Test
    void anotherGoogleAccountIsRefusedAndRevoked() throws Exception {
        Started s = startConnect();
        GOOGLE.willConnect("c-other", new FakeGoogle.Person("g-x", "ana.personal@gmail.com", true, "Ana", null),
                s.query().get("nonce"), "rt-other", GMAIL_READ);
        MockHttpServletResponse r = finish(s, "c-other");
        assertThat(r.getStatus()).isEqualTo(403);
        assertThat(r.getContentAsString()).contains("is not the one you sign in to Zer0 with");
        assertThat(GOOGLE.revoked).containsExactly("rt-other");
        assertThat(connections.find("smalltech", ana)).isEmpty();
    }

    @Test
    void disconnectingRevokesAtGoogleAndStopsLending() throws Exception {
        connect();
        assertThat(mvc.perform(post("/me/google/disconnect").cookie(browser.cookie()).param("tenant", "smalltech")
                .param("_csrf", "wrong")).andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(connections.find("smalltech", ana)).isPresent();
        mvc.perform(post("/me/google/disconnect").cookie(browser.cookie()).param("tenant", "smalltech")
                .param("_csrf", browser.csrf()));
        assertThat(connections.find("smalltech", ana)).isEmpty();
        assertThat(GOOGLE.revoked).containsExactly("rt-ana");
        assertThat(json(borrow("editor", "google:gmail.read")).get("error_description").getAsString())
                .contains("Google is not connected");
    }

    @Test
    void aConnectionGoogleNoLongerAcceptsIsRemoved() throws Exception {
        connect();
        GOOGLE.refreshTokens.clear(); // the person removed Zer0 in their Google account
        assertThat(json(borrow("editor", "google:gmail.read")).get("error_description").getAsString())
                .contains("Google no longer accepts your connection");
        assertThat(connections.find("smalltech", ana)).isEmpty();
    }

    @Test
    void nothingToConnectWhenNoAgentUsesGoogleAndOnlyMembersMayConnect() throws Exception {
        jdbc.sql("DELETE FROM agent_link").update();
        assertThat(me()).doesNotContain("<h2 id=\"google\">");
        assertThat(mvc.perform(get("/me/google/connect").param("tenant", "smalltech").cookie(browser.cookie()))
                .andReturn().getResponse().getContentAsString()).contains("nothing to connect");
        assertThat(mvc.perform(get("/me/google/connect").param("tenant", "other").cookie(browser.cookie()))
                .andReturn().getResponse().getStatus()).isEqualTo(403);
    }
}
