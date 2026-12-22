package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.zer0.identity.Secrets;
import com.zer0.support.FakeGoogle;
import com.zer0.support.IdentityData;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Zer0 as the agents' OIDC provider (contract section B): discovery, JWKS, authorize, token, every refusal. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class OidcProviderTest {

    static final String SALES0_SECRET = "s0-oidc-secret-1234567890-abcdefghijkl";
    static final String TOOLS0_SECRET = "t0-oidc-secret-0987654321-abcdefghijkl";
    static final String CALLBACK = "https://sales0.smalltech.in/auth/zer0/callback";
    static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk-and-some-more";
    static final String CHALLENGE = Secrets.s256(VERIFIER);

    static final FakeGoogle google;

    static {
        try {
            google = new FakeGoogle();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stopGoogle() {
        google.close();
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
        registry.add("zer0.identity.google.client-id", () -> FakeGoogle.CLIENT_ID);
        registry.add("zer0.identity.google.client-secret", () -> FakeGoogle.CLIENT_SECRET);
        registry.add("zer0.identity.google.authorization-uri", () -> google.base() + "/auth");
        registry.add("zer0.identity.google.token-uri", () -> google.base() + "/token");
        registry.add("zer0.identity.google.jwks-uri", () -> google.base() + "/jwks");
        registry.add("zer0.identity.oidc-clients", () -> "sales0=" + CALLBACK
                + " http://localhost:8080/auth/zer0/callback;tools0=https://tools0.smalltech.in/auth/zer0/callback;"
                + "bad=ftp://x;evil=https://e.example/cb#frag;weak=https://weak.example/cb");
        registry.add("ZER0_OIDC_SECRET_SALES0", () -> SALES0_SECRET);
        registry.add("ZER0_OIDC_SECRET_TOOLS0", () -> TOOLS0_SECRET);
        registry.add("ZER0_OIDC_SECRET_WEAK", () -> "short-secret");
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    com.zer0.identity.OidcClients clients;

    String ana;
    IdentityData.Browser browser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        clients.syncFromEnvironment();
        ana = IdentityData.user(jdbc, "ana@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "sales0", "editor");
        browser = IdentityData.signIn(jdbc, ana);
        google.tokenRequests.clear();
    }

    static MockHttpServletRequestBuilder authorize(Map<String, String> overrides) {
        Map<String, String> p = new java.util.LinkedHashMap<>(Map.of("response_type", "code", "client_id", "sales0",
                "redirect_uri", CALLBACK, "scope", "openid email profile", "state", "st+ate/1=", "nonce", "n-0S6",
                "code_challenge", CHALLENGE, "code_challenge_method", "S256"));
        p.putAll(overrides);
        var b = get("/oauth2/authorize");
        p.forEach((k, v) -> {
            if (v != null) {
                b.param(k, v);
            }
        });
        return b;
    }

    static Map<String, String> query(String location) {
        return GoogleSignInTest.query(URI.create(location).getRawQuery());
    }

    /** Signs in through /oauth2/authorize and returns the code. */
    String code(Map<String, String> overrides) throws Exception {
        String location = mvc.perform(authorize(overrides).cookie(browser.cookie())).andExpect(status().isFound())
                .andReturn().getResponse().getHeader("Location");
        assertThat(location).startsWith(CALLBACK + "?");
        Map<String, String> q = query(location);
        assertThat(q.get("state")).isEqualTo("st+ate/1=");
        return q.get("code");
    }

    static String basic(String id, String secret) {
        return "Basic " + Base64.getEncoder().encodeToString((id + ":" + secret).getBytes(StandardCharsets.UTF_8));
    }

    MockHttpServletResponse token(String auth, String code, String redirectUri, String verifier) throws Exception {
        var b = post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "authorization_code").param("code", code).param("redirect_uri", redirectUri);
        if (verifier != null) {
            b.param("code_verifier", verifier);
        }
        if (auth != null) {
            b.header("Authorization", auth);
        }
        return mvc.perform(b).andReturn().getResponse();
    }

    static JsonObject json(MockHttpServletResponse r) throws Exception {
        return JsonParser.parseString(r.getContentAsString()).getAsJsonObject();
    }

    @Test
    void discoveryAndJwksDescribeTheProvider() throws Exception {
        JsonObject d = json(mvc.perform(get("/.well-known/openid-configuration")).andExpect(status().isOk()).andReturn()
                .getResponse());
        assertThat(d.get("issuer").getAsString()).isEqualTo("http://localhost:8090");
        assertThat(d.get("authorization_endpoint").getAsString()).isEqualTo("http://localhost:8090/oauth2/authorize");
        assertThat(d.get("token_endpoint").getAsString()).isEqualTo("http://localhost:8090/oauth2/token");
        assertThat(d.get("jwks_uri").getAsString()).isEqualTo("http://localhost:8090/.well-known/jwks.json");
        assertThat(d.get("code_challenge_methods_supported").toString()).isEqualTo("[\"S256\"]");
        assertThat(d.get("id_token_signing_alg_values_supported").toString()).isEqualTo("[\"RS256\"]");
        assertThat(d.get("prompt_values_supported").toString()).isEqualTo("[\"none\",\"login\",\"select_account\"]");
        JWKSet jwks = JWKSet.parse(mvc.perform(get("/.well-known/jwks.json")).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString());
        assertThat(jwks.getKeys()).hasSize(1);
        assertThat(jwks.getKeys().get(0).isPrivate()).isFalse();
        assertThat(jwks.getKeys().get(0).getKeyID()).isNotBlank();
    }

    @Test
    void theHappyPathGivesAnIdTokenThatVerifiesWithTheJwks() throws Exception {
        String code = code(Map.of());
        MockHttpServletResponse r = token(basic("sales0", SALES0_SECRET), code, CALLBACK, VERIFIER);
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getHeader("Cache-Control")).contains("no-store");
        JsonObject body = json(r);
        assertThat(body.get("token_type").getAsString()).isEqualTo("Bearer");
        SignedJWT jwt = SignedJWT.parse(body.get("id_token").getAsString());

        RSAKey key = (RSAKey) JWKSet.parse(mvc.perform(get("/.well-known/jwks.json")).andReturn().getResponse()
                .getContentAsString()).getKeyByKeyId(jwt.getHeader().getKeyID());
        assertThat(jwt.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
        assertThat(jwt.verify(new RSASSAVerifier(key))).isTrue();
        JWTClaimsSet c = jwt.getJWTClaimsSet();
        assertThat(c.getIssuer()).isEqualTo("http://localhost:8090");
        assertThat(c.getAudience()).containsExactly("sales0");
        assertThat(c.getSubject()).isEqualTo(ana).startsWith("u_");
        assertThat(c.getStringClaim("email")).isEqualTo("ana@smalltech.in");
        assertThat(c.getBooleanClaim("email_verified")).isTrue();
        assertThat(c.getStringClaim("name")).isEqualTo("ana");
        assertThat(c.getStringClaim("nonce")).isEqualTo("n-0S6");
        assertThat(c.getStringClaim("tenant")).isEqualTo("smalltech");
        assertThat(c.getStringListClaim("roles")).containsExactly("editor");
        assertThat(c.getClaim("typ")).isNull(); // only X-Zer0-Identity tokens carry typ
        long life = (c.getExpirationTime().getTime() - c.getIssueTime().getTime()) / 1000;
        assertThat(life).isPositive().isLessThanOrEqualTo(300);

        // A second redemption of the same code is refused.
        MockHttpServletResponse again = token(basic("sales0", SALES0_SECRET), code, CALLBACK, VERIFIER);
        assertThat(again.getStatus()).isEqualTo(400);
        assertThat(json(again).get("error").getAsString()).isEqualTo("invalid_grant");
        // The code itself is stored only as a hash.
        assertThat(jdbc.sql("SELECT count(*) FROM oidc_code WHERE encode(code_hash, 'escape') LIKE ?").param("%" + code + "%")
                .query(Long.class).single()).isZero();
    }

    @Test
    void withoutAZer0SessionThePersonIsSentToSignInAndBack() throws Exception {
        String location = mvc.perform(authorize(Map.of())).andExpect(status().isFound()).andReturn().getResponse()
                .getHeader("Location");
        assertThat(location).startsWith("/login?return_to=");
        String back = java.net.URLDecoder.decode(location.substring("/login?return_to=".length()), StandardCharsets.UTF_8);
        assertThat(back).startsWith("/oauth2/authorize?").contains("client_id=sales0");
        assertThat(jdbc.sql("SELECT count(*) FROM oidc_code").query(Long.class).single()).isZero();
    }

    @Test
    void anUnknownClientOrARedirectUriNotRegisteredIsShownNotRedirected() throws Exception {
        for (Map<String, String> bad : List.of(Map.of("client_id", "nobody"), Map.of("redirect_uri", "https://evil.example/cb"),
                Map.of("redirect_uri", CALLBACK + "/"), Map.of("redirect_uri", CALLBACK + "?x=1"),
                Map.of("client_id", "bad"), Map.of("client_id", "evil"))) {
            MockHttpServletResponse r = mvc.perform(authorize(bad).cookie(browser.cookie())).andReturn().getResponse();
            assertThat(r.getStatus()).as(bad.toString()).isEqualTo(400);
            assertThat(r.getHeader("Location")).isNull();
        }
        // The second registered URI of sales0 works too (http only because it is localhost).
        String location = mvc.perform(authorize(Map.of("redirect_uri", "http://localhost:8080/auth/zer0/callback"))
                .cookie(browser.cookie())).andExpect(status().isFound()).andReturn().getResponse().getHeader("Location");
        assertThat(location).startsWith("http://localhost:8080/auth/zer0/callback?code=");
        assertThat(jdbc.sql("SELECT count(*) FROM oidc_code").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void pkceIsRequiredAndOnlyS256() throws Exception {
        Map<String, String> noChallenge = new java.util.HashMap<>();
        noChallenge.put("code_challenge", null);
        for (Map<String, String> bad : List.of(noChallenge, Map.of("code_challenge_method", "plain"),
                Map.of("code_challenge", "short"), Map.of("response_type", "token"), Map.of("scope", "email"),
                Map.of("tenant", "Not A Slug"))) {
            String location = mvc.perform(authorize(bad).cookie(browser.cookie())).andExpect(status().isFound())
                    .andReturn().getResponse().getHeader("Location");
            Map<String, String> q = query(location);
            assertThat(location).as(bad.toString()).startsWith(CALLBACK + "?error=");
            assertThat(q).doesNotContainKey("code");
            assertThat(q.get("state")).isEqualTo("st+ate/1=");
        }
        assertThat(jdbc.sql("SELECT count(*) FROM oidc_code").query(Long.class).single()).isZero();
    }

    @Test
    void noRoleForTheClientAgentMeansNoCode() throws Exception {
        MockHttpServletResponse r = mvc.perform(authorize(Map.of("client_id", "tools0",
                "redirect_uri", "https://tools0.smalltech.in/auth/zer0/callback")).cookie(browser.cookie()))
                .andReturn().getResponse();
        assertThat(r.getStatus()).isEqualTo(403);
        assertThat(r.getHeader("Location")).isNull();
        assertThat(r.getContentAsString()).contains("You don't have access to tools0 in smalltech. Ask an admin.");
        // Not a member of any tenant at all.
        String bob = IdentityData.user(jdbc, "bob@gmail.com");
        MockHttpServletResponse none = mvc.perform(authorize(Map.of()).cookie(IdentityData.signIn(jdbc, bob).cookie()))
                .andReturn().getResponse();
        assertThat(none.getStatus()).isEqualTo(403);
        assertThat(none.getContentAsString()).contains("have access to sales0");
        assertThat(jdbc.sql("SELECT count(*) FROM oidc_code").query(Long.class).single()).isZero();
    }

    @Test
    void someoneInSeveralTenantsChoosesOrNamesOne() throws Exception {
        IdentityData.tenant(jdbc, "acme", "Acme Corp");
        IdentityData.member(jdbc, "acme", ana, "admin");
        IdentityData.role(jdbc, "acme", ana, "sales0", "viewer");
        MockHttpServletResponse chooser = mvc.perform(authorize(Map.of()).cookie(browser.cookie())).andReturn().getResponse();
        assertThat(chooser.getStatus()).isEqualTo(200);
        assertThat(chooser.getContentAsString()).contains("Acme Corp").contains("smallTech").contains("tenant=acme")
                .contains("tenant=smalltech");
        assertThat(jdbc.sql("SELECT count(*) FROM oidc_code").query(Long.class).single()).isZero();

        String code = code(Map.of("tenant", "acme"));
        JWTClaimsSet c = SignedJWT.parse(json(token(basic("sales0", SALES0_SECRET), code, CALLBACK, VERIFIER))
                .get("id_token").getAsString()).getJWTClaimsSet();
        assertThat(c.getStringClaim("tenant")).isEqualTo("acme");
        assertThat(c.getStringListClaim("roles")).containsExactly("viewer");

        // A tenant they do not belong to: no access, no code.
        IdentityData.tenant(jdbc, "other", "Other");
        assertThat(mvc.perform(authorize(Map.of("tenant", "other")).cookie(browser.cookie())).andReturn().getResponse()
                .getStatus()).isEqualTo(403);
    }

    @Test
    void theTokenEndpointRefusesBadClientsSecretsAndAuthMethods() throws Exception {
        String code = code(Map.of());
        for (String auth : new String[] {null, basic("sales0", "wrong"), basic("sales0", SALES0_SECRET + "x"),
                basic("nobody", SALES0_SECRET), basic("tools0", SALES0_SECRET), "Bearer " + SALES0_SECRET, "Basic !!!"}) {
            MockHttpServletResponse r = token(auth, code, CALLBACK, VERIFIER);
            assertThat(r.getStatus()).as(String.valueOf(auth)).isEqualTo(401);
            assertThat(json(r).get("error").getAsString()).isEqualTo("invalid_client");
            assertThat(r.getHeader("WWW-Authenticate")).startsWith("Basic");
        }
        // client_secret_post is not accepted either.
        MockHttpServletResponse post = mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "authorization_code").param("code", code).param("redirect_uri", CALLBACK)
                .param("code_verifier", VERIFIER).param("client_id", "sales0").param("client_secret", SALES0_SECRET))
                .andReturn().getResponse();
        assertThat(post.getStatus()).isEqualTo(401);
        // None of those burned the code: the right client can still redeem it.
        assertThat(token(basic("sales0", SALES0_SECRET), code, CALLBACK, VERIFIER).getStatus()).isEqualTo(200);
    }

    @Test
    void theCodeIsBoundToClientRedirectUriAndVerifier() throws Exception {
        assertGrantRefused(token(basic("sales0", SALES0_SECRET), code(Map.of()), CALLBACK, "x".repeat(43)));
        assertGrantRefused(token(basic("sales0", SALES0_SECRET), code(Map.of()), CALLBACK, null));
        assertGrantRefused(token(basic("sales0", SALES0_SECRET), code(Map.of()), "http://localhost:8080/auth/zer0/callback",
                VERIFIER));
        // A code issued to sales0 presented by tools0 (with tools0's own valid secret).
        assertGrantRefused(token(basic("tools0", TOOLS0_SECRET), code(Map.of()), CALLBACK, VERIFIER));
        assertGrantRefused(token(basic("sales0", SALES0_SECRET), "made-up-code", CALLBACK, VERIFIER));
    }

    @Test
    void anExpiredCodeIsRefused() throws Exception {
        String code = code(Map.of());
        jdbc.sql("UPDATE oidc_code SET expires_at = now() - interval '1 second'").update();
        assertGrantRefused(token(basic("sales0", SALES0_SECRET), code, CALLBACK, VERIFIER));
    }

    @Test
    void aRoleRemovedBeforeTheExchangeMeansNoToken() throws Exception {
        String code = code(Map.of());
        jdbc.sql("DELETE FROM agent_role").update();
        assertGrantRefused(token(basic("sales0", SALES0_SECRET), code, CALLBACK, VERIFIER));
    }

    @Test
    void aCodeIsRedeemedOnceEvenWhenTwoExchangesRace() throws Exception {
        String code = code(Map.of());
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Future<Integer>> results = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                results.add(pool.submit(() -> token(basic("sales0", SALES0_SECRET), code, CALLBACK, VERIFIER).getStatus()));
            }
            List<Integer> statuses = new java.util.ArrayList<>();
            for (var f : results) {
                statuses.add(f.get());
            }
            assertThat(statuses).containsOnlyOnce(200);
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void anUnknownGrantTypeIsRefused() throws Exception {
        MockHttpServletResponse r = mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic("sales0", SALES0_SECRET)).param("grant_type", "client_credentials"))
                .andReturn().getResponse();
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(json(r).get("error").getAsString()).isEqualTo("unsupported_grant_type");
    }

    @Test
    void onlyValidClientsFromTheEnvironmentAreRegisteredAndOnlySecretHashesAreStored() {
        assertThat(jdbc.sql("SELECT client_id FROM oidc_client ORDER BY 1").query(String.class).list())
                .containsExactly("sales0", "tools0", "weak");
        // A secret shorter than 32 characters is not accepted: that client has no secret.
        assertThat(clients.authenticate("weak", "short-secret")).isEmpty();
        byte[] hash = jdbc.sql("SELECT secret_hash FROM oidc_client WHERE client_id = 'sales0'").query(byte[].class).single();
        assertThat(hash).isEqualTo(Secrets.sha256(SALES0_SECRET));
    }

    static void assertGrantRefused(MockHttpServletResponse r) throws Exception {
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(json(r).get("error").getAsString()).isEqualTo("invalid_grant");
        assertThat(r.getContentAsString()).doesNotContain("id_token");
    }

    /** Review finding 6: a failed exchange (wrong client, redirect URI or verifier) does not burn the code. */
    @Test
    void aFailedExchangeDoesNotBurnTheCode() throws Exception {
        String code = code(Map.of());
        assertGrantRefused(token(basic("tools0", TOOLS0_SECRET), code, CALLBACK, VERIFIER));
        assertGrantRefused(token(basic("sales0", SALES0_SECRET), code, "http://localhost:8080/auth/zer0/callback", VERIFIER));
        assertGrantRefused(token(basic("sales0", SALES0_SECRET), code, CALLBACK, "y".repeat(43)));
        assertThat(token(basic("sales0", SALES0_SECRET), code, CALLBACK, VERIFIER).getStatus()).isEqualTo(200);
    }

    @Test
    void codeVerifierAndRedirectUriAreReadOnlyFromTheBody() throws Exception {
        String code = code(Map.of());
        MockHttpServletResponse r = mvc.perform(post("/oauth2/token?code=" + code + "&code_verifier=" + VERIFIER)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).header("Authorization", basic("sales0", SALES0_SECRET))
                .param("grant_type", "authorization_code").param("redirect_uri", CALLBACK)).andReturn().getResponse();
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(json(r).get("error").getAsString()).isEqualTo("invalid_request");
        assertThat(token(basic("sales0", SALES0_SECRET), code, CALLBACK, VERIFIER).getStatus()).isEqualTo(200);
    }

    @Test
    void httpsResponsesCarryHsts() throws Exception {
        assertThat(mvc.perform(get("/.well-known/openid-configuration").header("X-Forwarded-Proto", "https"))
                .andReturn().getResponse().getHeader("Strict-Transport-Security")).contains("max-age=");
        assertThat(mvc.perform(get("/.well-known/openid-configuration")).andReturn().getResponse()
                .getHeader("Strict-Transport-Security")).isNull();
    }

    // ---- OIDC prompt (none / login / select_account) and the Google round trip ----

    static final String LOGIN_SELECT = "/login?prompt=select_account&return_to=";

    /** Where Google sent the browser back (the callback's answer) and the cookies it now holds. */
    record RoundTrip(MockHttpServletResponse callback, Cookie session) {}

    /**
     * Follows a Location to /login with the given cookies, checks it goes to (fake) Google, lets Google answer as
     * this person (or with an error), and returns the callback's response.
     */
    RoundTrip throughGoogle(String loginLocation, Cookie session, FakeGoogle.Person person, String googleError)
            throws Exception {
        var login = follow(loginLocation);
        if (session != null) {
            login.cookie(session);
        }
        MockHttpServletResponse started = mvc.perform(login).andExpect(status().isFound()).andReturn().getResponse();
        String atGoogle = started.getHeader("Location");
        assertThat(atGoogle).startsWith(google.base() + "/auth?");
        Map<String, String> g = query(atGoogle);
        assertThat(g).containsEntry("prompt", "select_account");
        Cookie loginCookie = started.getCookie("__Host-zer0_login");
        assertThat(loginCookie).isNotNull();
        var callback = get("/auth/google/callback").param("state", g.get("state"));
        if (googleError != null) {
            callback.param("error", googleError);
        } else {
            google.willAnswer("gc-" + person.sub(), person, g.get("nonce"));
            callback.param("code", "gc-" + person.sub());
        }
        callback.cookie(session == null ? new Cookie[] {loginCookie} : new Cookie[] {loginCookie, session});
        MockHttpServletResponse r = mvc.perform(callback).andReturn().getResponse();
        return new RoundTrip(r, r.getCookie("__Host-zer0_session"));
    }

    /**
     * A GET of a same-site Location as a browser on a servlet container sends it: the query decoded as form data
     * ('+' is a space), which MockMvc's URI parsing does not do.
     */
    static MockHttpServletRequestBuilder follow(String location) {
        int q = location.indexOf('?');
        var b = get(q < 0 ? location : location.substring(0, q));
        if (q >= 0) {
            for (String pair : location.substring(q + 1).split("&")) {
                int eq = pair.indexOf('=');
                b.param(java.net.URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return b;
    }

    FakeGoogle.Person googlePerson(String userId, String email) {
        // IdentityData.user stores google_sub = "g-" + id.
        return new FakeGoogle.Person("g-" + userId, email, true, email.substring(0, email.indexOf('@')), null);
    }

    /** Follows the callback's redirect back to /oauth2/authorize; asserts it lands on the client with a code. */
    String resume(RoundTrip trip) throws Exception {
        assertThat(trip.callback().getStatus()).isEqualTo(302);
        String back = trip.callback().getHeader("Location");
        assertThat(back).startsWith("/oauth2/authorize?").doesNotContain("prompt");
        assertThat(trip.session()).isNotNull();
        String location = mvc.perform(follow(back).cookie(trip.session())).andExpect(status().isFound())
                .andReturn().getResponse().getHeader("Location");
        // Not to /login again: no loop.
        assertThat(location).startsWith(CALLBACK + "?code=");
        Map<String, String> q = query(location);
        assertThat(q.get("state")).isEqualTo("st+ate/1=");
        return q.get("code");
    }

    String subOf(String code) throws Exception {
        MockHttpServletResponse r = token(basic("sales0", SALES0_SECRET), code, CALLBACK, VERIFIER);
        assertThat(r.getStatus()).isEqualTo(200);
        return SignedJWT.parse(json(r).get("id_token").getAsString()).getJWTClaimsSet().getSubject();
    }

    long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    boolean sessionRowExists(Cookie session) {
        return jdbc.sql("SELECT count(*) FROM web_session WHERE id_hash = ?").param(Secrets.sha256(session.getValue()))
                .query(Long.class).single() == 1;
    }

    String sessionUser(Cookie session) {
        return jdbc.sql("SELECT user_id FROM web_session WHERE id_hash = ?").param(Secrets.sha256(session.getValue()))
                .query(String.class).single();
    }

    @Test
    void signedOutWithoutPromptGoesThroughGoogleAndBackToACode() throws Exception {
        String location = mvc.perform(authorize(Map.of())).andExpect(status().isFound()).andReturn().getResponse()
                .getHeader("Location");
        assertThat(location).startsWith("/login?return_to=");
        RoundTrip trip = throughGoogle(location, null, googlePerson(ana, "ana@smalltech.in"), null);
        String code = resume(trip);
        assertThat(subOf(code)).isEqualTo(ana);
        assertThat(sessionUser(trip.session())).isEqualTo(ana);
    }

    @Test
    void signedOutWithSelectAccountGoesThroughGoogleAndBackToACode() throws Exception {
        String location = mvc.perform(authorize(Map.of("prompt", "select_account"))).andExpect(status().isFound())
                .andReturn().getResponse().getHeader("Location");
        assertThat(location).startsWith(LOGIN_SELECT);
        String code = resume(throughGoogle(location, null, googlePerson(ana, "ana@smalltech.in"), null));
        assertThat(subOf(code)).isEqualTo(ana);
        assertThat(count("oidc_code")).isEqualTo(1);
    }

    @Test
    void signedInWithoutPromptGetsACodeSilently() throws Exception {
        String code = code(Map.of());
        assertThat(subOf(code)).isEqualTo(ana);
        assertThat(google.tokenRequests).isEmpty();
    }

    @Test
    void signedInWithSelectAccountOrLoginIsAskedAgainAndGetsExactlyOneCode() throws Exception {
        for (String prompt : List.of("select_account", "login", "consent select_account")) {
            google.tokenRequests.clear();
            jdbc.sql("DELETE FROM oidc_code").update();
            IdentityData.Browser b = IdentityData.signIn(jdbc, ana);
            MockHttpServletResponse r = mvc.perform(authorize(Map.of("prompt", prompt)).cookie(b.cookie()))
                    .andExpect(status().isFound()).andReturn().getResponse();
            String location = r.getHeader("Location");
            assertThat(location).as(prompt).startsWith(LOGIN_SELECT);
            String back = java.net.URLDecoder.decode(location.substring(LOGIN_SELECT.length()), StandardCharsets.UTF_8);
            assertThat(back).startsWith("/oauth2/authorize?").contains("client_id=sales0").doesNotContain("prompt");
            // No code yet, although a session exists.
            assertThat(count("oidc_code")).isZero();

            // /login goes to Google even though the browser has a Zer0 session.
            RoundTrip trip = throughGoogle(location, b.cookie(), googlePerson(ana, "ana@smalltech.in"), null);
            assertThat(google.tokenRequests).hasSize(1);
            String code = resume(trip);
            assertThat(count("oidc_code")).isEqualTo(1);
            assertThat(subOf(code)).isEqualTo(ana);
        }
    }

    @Test
    void pickingAnotherAccountAtGoogleSwitchesTheZer0SessionToThatPerson() throws Exception {
        String bea = IdentityData.user(jdbc, "bea@smalltech.in");
        IdentityData.member(jdbc, "smalltech", bea, "member");
        IdentityData.role(jdbc, "smalltech", bea, "sales0", "viewer");

        String location = mvc.perform(authorize(Map.of("prompt", "select_account")).cookie(browser.cookie()))
                .andExpect(status().isFound()).andReturn().getResponse().getHeader("Location");
        RoundTrip trip = throughGoogle(location, browser.cookie(), googlePerson(bea, "bea@smalltech.in"), null);
        String code = resume(trip);

        // The code is for Bea, not Ana.
        assertThat(jdbc.sql("SELECT user_id FROM oidc_code").query(String.class).single()).isEqualTo(bea);
        MockHttpServletResponse t = token(basic("sales0", SALES0_SECRET), code, CALLBACK, VERIFIER);
        JWTClaimsSet c = SignedJWT.parse(json(t).get("id_token").getAsString()).getJWTClaimsSet();
        assertThat(c.getSubject()).isEqualTo(bea);
        assertThat(c.getStringClaim("email")).isEqualTo("bea@smalltech.in");
        assertThat(c.getStringListClaim("roles")).containsExactly("viewer");

        // The browser's Zer0 session is now Bea's; Ana's old session row is gone.
        assertThat(sessionUser(trip.session())).isEqualTo(bea);
        assertThat(sessionRowExists(browser.cookie())).isFalse();
        assertThat(count("web_session")).isEqualTo(1);
        mvc.perform(get("/me").cookie(browser.cookie())).andExpect(status().isFound());
    }

    @Test
    void aCancelledGoogleSignInIssuesNoCodeAndKeepsTheOldSession() throws Exception {
        String location = mvc.perform(authorize(Map.of("prompt", "select_account")).cookie(browser.cookie()))
                .andExpect(status().isFound()).andReturn().getResponse().getHeader("Location");
        RoundTrip trip = throughGoogle(location, browser.cookie(), null, "access_denied");
        assertThat(trip.callback().getStatus()).isEqualTo(400);
        assertThat(trip.callback().getHeader("Location")).isNull();
        assertThat(trip.callback().getContentAsString()).contains("Sign-in failed");
        assertThat(trip.session()).isNull();
        assertThat(count("oidc_code")).isZero();
        assertThat(google.tokenRequests).isEmpty();
        // The person did not switch: still Ana.
        assertThat(sessionUser(browser.cookie())).isEqualTo(ana);
        assertThat(count("web_session")).isEqualTo(1);
    }

    @Test
    void aTamperedStateAtTheCallbackChangesNoSessionAndIssuesNoCode() throws Exception {
        MockHttpServletResponse started = mvc.perform(follow(LOGIN_SELECT + "%2Fme").cookie(browser.cookie()))
                .andExpect(status().isFound()).andReturn().getResponse();
        Cookie loginCookie = started.getCookie("__Host-zer0_login");
        String bea = IdentityData.user(jdbc, "bea@smalltech.in");
        google.willAnswer("gc-x", googlePerson(bea, "bea@smalltech.in"), query(started.getHeader("Location")).get("nonce"));
        for (String state : List.of("made-up", "")) {
            MockHttpServletResponse r = mvc.perform(get("/auth/google/callback").param("state", state)
                    .param("code", "gc-x").cookie(loginCookie, browser.cookie())).andReturn().getResponse();
            assertThat(r.getStatus()).isEqualTo(400);
            assertThat(r.getCookie("__Host-zer0_session")).isNull();
        }
        assertThat(google.tokenRequests).isEmpty();
        assertThat(sessionUser(browser.cookie())).isEqualTo(ana);
        assertThat(count("web_session")).isEqualTo(1);
        assertThat(count("oidc_code")).isZero();
    }

    @Test
    void loginWithSelectAccountStillOnlyReturnsToAPathOnZer0() throws Exception {
        for (String target : List.of("https://evil.example", "//evil.example/x")) {
            String location = LOGIN_SELECT + java.net.URLEncoder.encode(target, StandardCharsets.UTF_8);
            RoundTrip trip = throughGoogle(location, browser.cookie(), googlePerson(ana, "ana@smalltech.in"), null);
            assertThat(trip.callback().getHeader("Location")).as(target).isEqualTo("/me");
        }
        // Without prompt, an existing session is still just sent to the target (unchanged).
        assertThat(mvc.perform(get("/login").param("return_to", "/admin").cookie(IdentityData.signIn(jdbc, ana).cookie()))
                .andExpect(status().isFound()).andReturn().getResponse().getHeader("Location")).isEqualTo("/admin");
    }

    @Test
    void promptNoneNeverShowsAPage() throws Exception {
        // With a session: a code, as without prompt.
        assertThat(subOf(code(Map.of("prompt", "none")))).isEqualTo(ana);

        // Without a session: login_required back at the client, with state.
        String location = mvc.perform(authorize(Map.of("prompt", "none"))).andExpect(status().isFound()).andReturn()
                .getResponse().getHeader("Location");
        assertThat(location).startsWith(CALLBACK + "?error=login_required");
        assertThat(query(location).get("state")).isEqualTo("st+ate/1=");

        // The chooser would be needed: interaction_required.
        IdentityData.tenant(jdbc, "acme", "Acme Corp");
        IdentityData.member(jdbc, "acme", ana, "admin");
        IdentityData.role(jdbc, "acme", ana, "sales0", "viewer");
        location = mvc.perform(authorize(Map.of("prompt", "none")).cookie(browser.cookie())).andExpect(status().isFound())
                .andReturn().getResponse().getHeader("Location");
        assertThat(location).startsWith(CALLBACK + "?error=interaction_required");
        assertThat(query(location).get("state")).isEqualTo("st+ate/1=");
        // Naming the tenant works with prompt=none.
        assertThat(code(Map.of("prompt", "none", "tenant", "acme"))).isNotBlank();

        // none with anything else is invalid.
        location = mvc.perform(authorize(Map.of("prompt", "none login")).cookie(browser.cookie()))
                .andExpect(status().isFound()).andReturn().getResponse().getHeader("Location");
        assertThat(location).startsWith(CALLBACK + "?error=invalid_request");
        assertThat(query(location).get("error_description")).contains("prompt=none");
        assertThat(count("oidc_code")).isEqualTo(2);
    }

    @Test
    void promptNoneWithoutAccessIsAccessDeniedNotAPage() throws Exception {
        // A tenant the person is not a member of.
        IdentityData.tenant(jdbc, "acme", "Acme Corp");
        String location = mvc.perform(authorize(Map.of("prompt", "none", "tenant", "acme")).cookie(browser.cookie()))
                .andExpect(status().isFound()).andReturn().getResponse().getHeader("Location");
        assertThat(location).startsWith(CALLBACK + "?error=access_denied");
        assertThat(query(location).get("error_description")).isEqualTo("no access to sales0");
        assertThat(query(location).get("state")).isEqualTo("st+ate/1=");

        // A member with no role for this agent.
        jdbc.sql("DELETE FROM agent_role").update();
        location = mvc.perform(authorize(Map.of("prompt", "none")).cookie(browser.cookie()))
                .andExpect(status().isFound()).andReturn().getResponse().getHeader("Location");
        assertThat(location).startsWith(CALLBACK + "?error=access_denied");
        assertThat(query(location).get("state")).isEqualTo("st+ate/1=");
        assertThat(count("oidc_code")).isZero();

        // Without prompt=none it is still the 403 page.
        mvc.perform(authorize(Map.of()).cookie(browser.cookie())).andExpect(status().isForbidden());
        assertThat(count("oidc_code")).isZero();
    }

    @Test
    void aRepeatedPromptIsInvalid() throws Exception {
        String location = mvc.perform(authorize(Map.of("prompt", "login")).param("prompt", "none")
                .cookie(browser.cookie())).andExpect(status().isFound()).andReturn().getResponse().getHeader("Location");
        assertThat(location).startsWith(CALLBACK + "?error=invalid_request");
        assertThat(query(location).get("error_description")).isEqualTo("prompt is repeated");
        assertThat(count("oidc_code")).isZero();
    }
}
