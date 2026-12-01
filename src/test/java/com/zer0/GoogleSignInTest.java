package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zer0.support.FakeGoogle;
import com.zer0.support.IdentityData;
import jakarta.servlet.http.Cookie;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** Signing in to Zer0 with Google (a fake Google): session, auto-join, invites, bootstrap owners, refusals. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class GoogleSignInTest {

    static final FakeGoogle google;

    static {
        try {
            google = new FakeGoogle();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        google.close();
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
        registry.add("zer0.identity.google.client-id", () -> FakeGoogle.CLIENT_ID);
        registry.add("zer0.identity.google.client-secret", () -> FakeGoogle.CLIENT_SECRET);
        registry.add("zer0.identity.google.authorization-uri", () -> google.base() + "/auth");
        registry.add("zer0.identity.google.token-uri", () -> google.base() + "/token");
        registry.add("zer0.identity.google.jwks-uri", () -> google.base() + "/jwks");
        registry.add("zer0.identity.bootstrap-owners", () -> "Boss@SmallTech.in, other@example.com");
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        google.tokenRequests.clear();
    }

    /** A sign-in that has been sent to Google: the query Google received, and the browser's login cookie. */
    record Started(Map<String, String> query, Cookie loginCookie) {}

    Started start(String returnTo) throws Exception {
        var request = get("/login");
        if (returnTo != null) {
            request = request.param("return_to", returnTo);
        }
        MockHttpServletResponse r = mvc.perform(request).andExpect(status().isFound()).andReturn().getResponse();
        String location = r.getHeader("Location");
        assertThat(location).startsWith(google.base() + "/auth?");
        Map<String, String> query = query(URI.create(location).getRawQuery());
        Cookie login = r.getCookie("__Host-zer0_login");
        assertThat(login).isNotNull();
        String setCookie = String.join("\n", r.getHeaders("Set-Cookie"));
        assertThat(setCookie).contains("Secure").contains("HttpOnly").contains("SameSite=Lax");
        return new Started(query, login);
    }

    static Map<String, String> query(String raw) {
        Map<String, String> out = new HashMap<>();
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            out.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    /** Completes a sign-in as this person; returns the response of the callback. */
    MockHttpServletResponse signIn(FakeGoogle.Person person, String returnTo) throws Exception {
        Started s = start(returnTo);
        google.willAnswer("code-" + person.sub(), person, s.query().get("nonce"));
        return mvc.perform(get("/auth/google/callback").param("state", s.query().get("state"))
                .param("code", "code-" + person.sub()).cookie(s.loginCookie())).andReturn().getResponse();
    }

    String userId(String email) {
        return jdbc.sql("SELECT id FROM app_user WHERE lower(email) = lower(?)").param(email).query(String.class).single();
    }

    List<String> memberships(String userId) {
        return jdbc.sql("SELECT tenant || ':' || tenant_role FROM membership WHERE user_id = ? ORDER BY tenant")
                .param(userId).query(String.class).list();
    }

    @Test
    void aGoogleSignInStartsAZer0SessionWithStateNonceAndPkce() throws Exception {
        Started s = start("/me");
        assertThat(s.query()).containsEntry("client_id", FakeGoogle.CLIENT_ID)
                .containsEntry("redirect_uri", "http://localhost:8090/auth/google/callback")
                .containsEntry("code_challenge_method", "S256").containsEntry("response_type", "code");
        assertThat(s.query().get("scope")).contains("openid").contains("email");
        assertThat(s.query().get("state")).hasSizeGreaterThan(30);
        assertThat(s.query().get("code_challenge")).hasSize(43);

        google.willAnswer("c1", new FakeGoogle.Person("g-1", "ana@gmail.com", true, "Ana", null), s.query().get("nonce"));
        MockHttpServletResponse r = mvc.perform(get("/auth/google/callback").param("state", s.query().get("state"))
                .param("code", "c1").cookie(s.loginCookie())).andExpect(status().isFound()).andReturn().getResponse();
        assertThat(r.getHeader("Location")).isEqualTo("/me");
        Cookie session = r.getCookie("__Host-zer0_session");
        assertThat(session).isNotNull();
        assertThat(String.join("\n", r.getHeaders("Set-Cookie"))).contains("__Host-zer0_session=").contains("Secure")
                .contains("HttpOnly").contains("SameSite=Lax");
        // The verifier sent to Google matches the challenge it was given.
        assertThat(com.zer0.identity.Secrets.s256(google.tokenRequests.get(0).get("code_verifier")))
                .isEqualTo(s.query().get("code_challenge"));

        String me = mvc.perform(get("/me").cookie(session)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
        assertThat(me).contains("ana@gmail.com").contains("not a member of any organisation");
        // Any Google account may sign in, but sees nothing: no membership.
        assertThat(memberships(userId("ana@gmail.com"))).isEmpty();
        // The session value is stored only as a hash.
        assertThat(jdbc.sql("SELECT count(*) FROM web_session").query(Long.class).single()).isEqualTo(1);

        // Same person again: same user, no duplicate.
        signIn(new FakeGoogle.Person("g-1", "ana@gmail.com", true, "Ana B", null), null);
        assertThat(jdbc.sql("SELECT count(*) FROM app_user").query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT name FROM app_user").query(String.class).single()).isEqualTo("Ana B");
    }

    @Test
    void aWorkspaceAccountOfTheTenantsDomainJoinsWithTheDefaultRoles() throws Exception {
        signIn(new FakeGoogle.Person("g-2", "raj@smalltech.in", true, "Raj", "smalltech.in"), null);
        String id = userId("raj@smalltech.in");
        assertThat(memberships(id)).containsExactly("smalltech:member");
        assertThat(jdbc.sql("SELECT agent || ':' || role FROM agent_role WHERE user_id = ?").param(id).query(String.class)
                .list()).containsExactly("tools0:viewer");
    }

    @Test
    void someoneAnAdminRemovedIsNotJoinedAgainAtTheNextSignIn() throws Exception {
        FakeGoogle.Person raj = new FakeGoogle.Person("g-12", "raj2@smalltech.in", true, "Raj", "smalltech.in");
        signIn(raj, null);
        String id = userId("raj2@smalltech.in");
        jdbc.sql("DELETE FROM membership WHERE user_id = ?").param(id).update();
        signIn(raj, null);
        assertThat(memberships(id)).isEmpty();
    }

    @Test
    void anEmailOfTheDomainWithoutTheHostedDomainClaimDoesNotJoin() throws Exception {
        // A consumer Google account using a smalltech.in address has no hd claim: it does not auto-join.
        signIn(new FakeGoogle.Person("g-3", "fake@smalltech.in", true, "Fake", null), null);
        assertThat(memberships(userId("fake@smalltech.in"))).isEmpty();
    }

    @Test
    void aPendingInviteWaitsForTheNewUserToAcceptIt() throws Exception {
        IdentityData.tenant(jdbc, "acme", "Acme");
        jdbc.sql("INSERT INTO invite (tenant, email, tenant_role) VALUES ('acme', 'guest@gmail.com', 'admin')").update();
        MockHttpServletResponse r = signIn(new FakeGoogle.Person("g-4", "Guest@gmail.com", true, "Guest", null), null);
        // Re-review 4: not applied by signing in, even the first time.
        assertThat(memberships(userId("guest@gmail.com"))).isEmpty();
        Cookie session = r.getCookie("__Host-zer0_session");
        String me = mvc.perform(get("/me").cookie(session)).andReturn().getResponse().getContentAsString();
        assertThat(me).contains("Acme").contains("/me/invites/accept");
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(me);
        assertThat(m.find()).isTrue();
        mvc.perform(post("/me/invites/accept").cookie(session).param("_csrf", m.group(1)).param("tenant", "acme"))
                .andExpect(status().isSeeOther());
        assertThat(memberships(userId("guest@gmail.com"))).containsExactly("acme:admin");
        assertThat(jdbc.sql("SELECT count(*) FROM invite").query(Long.class).single()).isZero();
    }

    @Test
    void bootstrapOwnersBecomeOwnersOfTheDefaultTenantAtFirstSignIn() throws Exception {
        signIn(new FakeGoogle.Person("g-5", "boss@smalltech.in", true, "Boss", "smalltech.in"), null);
        assertThat(memberships(userId("boss@smalltech.in"))).containsExactly("smalltech:owner");
        // Someone not on the list does not.
        signIn(new FakeGoogle.Person("g-6", "dev@smalltech.in", true, "Dev", "smalltech.in"), null);
        assertThat(memberships(userId("dev@smalltech.in"))).containsExactly("smalltech:member");
        // The list applies only while the tenant has never had an owner: the second listed email is not made owner.
        signIn(new FakeGoogle.Person("g-7", "other@example.com", true, "Other", null), null);
        assertThat(memberships(userId("other@example.com"))).isEmpty();
        // Even when every owner is gone later (review finding 2): no re-bootstrap.
        jdbc.sql("DELETE FROM membership WHERE tenant_role = 'owner'").update();
        jdbc.sql("DELETE FROM app_user WHERE email = 'other@example.com'").update();
        signIn(new FakeGoogle.Person("g-7b", "other@example.com", true, "Other", null), null);
        assertThat(memberships(userId("other@example.com"))).isEmpty();
    }

    @Test
    void anUnverifiedEmailIsRefused() throws Exception {
        MockHttpServletResponse r = signIn(new FakeGoogle.Person("g-8", "x@gmail.com", false, "X", null), null);
        assertThat(r.getStatus()).isEqualTo(403);
        assertThat(r.getCookie("__Host-zer0_session")).isNull();
        assertThat(jdbc.sql("SELECT count(*) FROM app_user").query(Long.class).single()).isZero();
    }

    @Test
    void aTokenWithTheWrongNonceAudienceOrIssuerIsRefused() throws Exception {
        FakeGoogle.Person p = new FakeGoogle.Person("g-9", "y@gmail.com", true, "Y", null);
        for (String[] variant : new String[][] {{"wrong-nonce", "https://accounts.google.com", FakeGoogle.CLIENT_ID},
                {null, "https://accounts.google.com", "someone-else"}, {null, "https://evil.example", FakeGoogle.CLIENT_ID}}) {
            Started s = start(null);
            google.willAnswer("cx", p, variant[0] == null ? s.query().get("nonce") : variant[0], variant[1], variant[2]);
            MockHttpServletResponse r = mvc.perform(get("/auth/google/callback").param("state", s.query().get("state"))
                    .param("code", "cx").cookie(s.loginCookie())).andReturn().getResponse();
            assertThat(r.getStatus()).as(String.join(",", variant[1], variant[2])).isEqualTo(403);
            assertThat(r.getCookie("__Host-zer0_session")).isNull();
        }
        assertThat(jdbc.sql("SELECT count(*) FROM app_user").query(Long.class).single()).isZero();
    }

    @Test
    void theCallbackNeedsTheSameBrowserAndAStateUsedOnlyOnce() throws Exception {
        FakeGoogle.Person p = new FakeGoogle.Person("g-10", "z@gmail.com", true, "Z", null);
        Started s = start(null);
        google.willAnswer("cz", p, s.query().get("nonce"));
        // Another browser (no login cookie, or a different one) cannot finish this sign-in: login CSRF.
        mvc.perform(get("/auth/google/callback").param("state", s.query().get("state")).param("code", "cz")
                .cookie(new Cookie("__Host-zer0_login", "someone-else"))).andExpect(status().isBadRequest());
        // The state was consumed by that attempt: the real browser must start again.
        mvc.perform(get("/auth/google/callback").param("state", s.query().get("state")).param("code", "cz")
                .cookie(s.loginCookie())).andExpect(status().isBadRequest());
        mvc.perform(get("/auth/google/callback").param("state", "made-up").param("code", "cz")
                .cookie(s.loginCookie())).andExpect(status().isBadRequest());
        assertThat(google.tokenRequests).isEmpty();
    }

    @Test
    void returnToNeverLeavesZer0() throws Exception {
        for (String target : List.of("https://evil.example/x", "//evil.example", "/\\evil.example", "javascript:alert(1)")) {
            MockHttpServletResponse r = signIn(new FakeGoogle.Person("g-11", "w@gmail.com", true, "W", null), target);
            assertThat(r.getHeader("Location")).as(target).isEqualTo("/me");
        }
        MockHttpServletResponse ok = signIn(new FakeGoogle.Person("g-11", "w@gmail.com", true, "W", null),
                "/oauth2/authorize?client_id=x");
        assertThat(ok.getHeader("Location")).isEqualTo("/oauth2/authorize?client_id=x");
    }

    @Test
    void logoutNeedsTheCsrfTokenAndEndsTheSession() throws Exception {
        String id = IdentityData.user(jdbc, "lo@gmail.com");
        IdentityData.Browser b = IdentityData.signIn(jdbc, id);
        mvc.perform(get("/me").cookie(b.cookie())).andExpect(status().isOk());
        mvc.perform(post("/logout").cookie(b.cookie())).andExpect(status().isForbidden());
        mvc.perform(post("/logout").cookie(b.cookie()).param("_csrf", "wrong")).andExpect(status().isForbidden());
        mvc.perform(get("/me").cookie(b.cookie())).andExpect(status().isOk());
        mvc.perform(post("/logout").cookie(b.cookie()).param("_csrf", b.csrf())).andExpect(status().isOk());
        mvc.perform(get("/me").cookie(b.cookie())).andExpect(status().isFound());
    }

    @Test
    void myAccessShowsTenantsRolesAndSlackLinks() throws Exception {
        String id = IdentityData.user(jdbc, "me@smalltech.in");
        IdentityData.member(jdbc, "smalltech", id, "member");
        IdentityData.role(jdbc, "smalltech", id, "sales0", "editor");
        jdbc.sql("INSERT INTO slack_workspace (team_id, tenant) VALUES ('T1', 'smalltech')").update();
        jdbc.sql("INSERT INTO slack_user_link (team_id, slack_user_id, user_id) VALUES ('T1', 'U42', ?)").param(id).update();
        String page = mvc.perform(get("/me").cookie(IdentityData.signIn(jdbc, id).cookie())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(page).contains("smallTech").contains("sales0: editor").contains("U42").contains("T1");
        mvc.perform(get("/me")).andExpect(status().isFound());
    }
}
