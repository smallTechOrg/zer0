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
import com.zer0.support.IdentityData;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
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

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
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
}
