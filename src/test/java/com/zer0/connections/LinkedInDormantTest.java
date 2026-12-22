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
import com.zer0.support.IdentityData;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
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
 * spec/identity.md C.7 is dormant by default: with a connections key but without ZER0_LINKEDIN_ENABLED, no surface
 * offers LinkedIn page lending.
 */
@SpringBootTest(properties = {
        "zer0.identity.oidc-clients=content0=https://content0.example/auth/zer0/callback",
        "zer0.mcp.servers=tools0=http://127.0.0.1:1/mcp",
        "ZER0_OIDC_SECRET_CONTENT0=" + LinkedInDormantTest.CONTENT0_SECRET})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class LinkedInDormantTest {

    static final String CONTENT0_SECRET = "c0-content0-secret-1234567890-abcdefghij";

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry r) {
        // A key is set, the switch is not: still off.
        r.add("zer0.linkedin.connections-key", () -> Base64.getEncoder().encodeToString(new byte[32]));
        r.add("zer0.figma.connections-key", () -> Base64.getEncoder().encodeToString(new byte[32]));
        r.add("zer0.linkedin.api-url", () -> "http://127.0.0.1:1");
        r.add("zer0.linkedin.oauth-url", () -> "http://127.0.0.1:1");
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
    String admin;
    IdentityData.Browser adminBrowser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        clients.syncFromEnvironment();
        ana = IdentityData.user(jdbc, "ana@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "content0", "editor");
        admin = IdentityData.user(jdbc, "admin@smalltech.in");
        IdentityData.member(jdbc, "smalltech", admin, "admin");
        adminBrowser = IdentityData.signIn(jdbc, admin);
    }

    @Test
    void offByDefault() {
        assertThat(linkedin.enabled()).isFalse();
        assertThat(linkedin.configured()).isFalse();
    }

    @Test
    void theConnectionsPageHasNoLinkedInSection() throws Exception {
        String html = mvc.perform(get("/admin/t/smalltech/connections").cookie(adminBrowser.cookie()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("<h2>Figma</h2>").doesNotContain("LinkedIn").doesNotContain("linkedin");
    }

    @Test
    void theAdminActionsAndOAuthCallbackAnswer404() throws Exception {
        for (String action : new String[] {"linkedin-app", "linkedin-page", "linkedin-remove"}) {
            assertThat(mvc.perform(post("/admin/t/smalltech/connections")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED).cookie(adminBrowser.cookie())
                    .param("_csrf", adminBrowser.csrf()).param("action", action)
                    .param("linkedin_client_id", "86abcdefghijkl").param("linkedin_client_secret", "secret")
                    .param("organization", "1001")).andReturn().getResponse().getStatus()).isEqualTo(404);
        }
        assertThat(mvc.perform(get("/admin/connections/linkedin/callback").cookie(adminBrowser.cookie())
                .param("code", "AQcode").param("state", "smalltech.1.x")).andReturn().getResponse().getStatus())
                .isEqualTo(404);
        assertThat(linkedin.find("smalltech")).isEmpty();
    }

    @Test
    void linkedinIsNotOfferedOnAgentLinks() throws Exception {
        String html = mvc.perform(get("/admin/t/smalltech/agent-links").cookie(adminBrowser.cookie()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("<option value=\"content0\"").contains("<option value=\"figma\"")
                .doesNotContain("<option value=\"linkedin\"").doesNotContain("linkedin");
    }

    @Test
    void theTokenExchangeRefusesLinkedIn() throws Exception {
        // Even a link left over from when it was on does not help.
        jdbc.sql("INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled) VALUES (?, ?, ?, ?, ?)")
                .param("smalltech").param("content0").param("linkedin").param("linkedin:post linkedin:read")
                .param(true).update();
        String identity = tokens.forAgentCall("content0", directory.user(ana).orElseThrow(), "smalltech", "viewer",
                "U0SLACK");
        MockHttpServletResponse r = mvc.perform(post("/oauth2/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(("content0:" + CONTENT0_SECRET)
                        .getBytes(StandardCharsets.UTF_8)))
                .param("grant_type", TokenExchange.GRANT_TYPE).param("subject_token", identity)
                .param("subject_token_type", TokenExchange.TYPE_JWT)
                .param("requested_token_type", TokenExchange.TYPE_ACCESS_TOKEN).param("audience", "linkedin")
                .param("scope", "linkedin:read")).andReturn().getResponse();
        assertThat(r.getStatus()).isEqualTo(400);
        JsonObject b = JsonParser.parseString(r.getContentAsString()).getAsJsonObject();
        assertThat(b.get("error").getAsString()).isEqualTo("invalid_target");
        assertThat(b.get("error_description").getAsString())
                .isEqualTo("LinkedIn page lending is switched off in this Zer0.");
    }
}
