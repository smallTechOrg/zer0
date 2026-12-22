package com.zer0.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.zer0.support.IdentityData;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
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
 * Contract v1.1 C.1–C.2 at Zer0's token and revocation endpoints: every allow and deny rule of the token-exchange
 * grant (jwt → delegation, jwt/delegation → identity for another agent), revocation, and the hooks that revoke.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class TokenExchangeTest {

    static final String ACCOUNT0_SECRET = "a0-oidc-secret-1234567890-abcdefghijklmn";
    static final String INBOX0_SECRET = "i0-oidc-secret-0987654321-abcdefghijklmn";
    static final String JWT = TokenExchange.TYPE_JWT;
    static final String DELEGATION = TokenExchange.TYPE_DELEGATION;
    static final String READ = "inbox0:invoices.read";
    static final String LINK_OFF = "account0 is not allowed to call inbox0 in smalltech. Ask a Zer0 admin to enable "
            + "the agent link.";

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
        registry.add("zer0.identity.oidc-clients", () -> "account0=http://127.0.0.1:3710/auth/zer0/callback;"
                + "inbox0=http://localhost:3000/auth/zer0/callback");
        registry.add("ZER0_OIDC_SECRET_ACCOUNT0", () -> ACCOUNT0_SECRET);
        registry.add("ZER0_OIDC_SECRET_INBOX0", () -> INBOX0_SECRET);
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
    SigningKeys keys;

    @Autowired
    Directory directory;

    @Autowired
    Delegations delegations;

    String ana;
    Directory.AppUser anaUser;

    @BeforeEach
    void reset() {
        IdentityData.reset(jdbc);
        clients.syncFromEnvironment();
        ana = IdentityData.user(jdbc, "ana@smalltech.in");
        IdentityData.member(jdbc, "smalltech", ana, "member");
        IdentityData.role(jdbc, "smalltech", ana, "account0", "editor");
        IdentityData.role(jdbc, "smalltech", ana, "inbox0", "viewer");
        anaUser = directory.user(ana).orElseThrow();
        link(true, READ);
    }

    void link(boolean enabled, String scopes) {
        jdbc.sql("DELETE FROM agent_link").update();
        jdbc.sql("INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled) VALUES (?, ?, ?, ?, ?)")
                .param("smalltech").param("account0").param("inbox0").param(scopes).param(enabled).update();
    }

    // ---- helpers ----

    static String basic(String id, String secret) {
        return "Basic " + Base64.getEncoder().encodeToString((id + ":" + secret).getBytes(StandardCharsets.UTF_8));
    }

    String idToken() {
        return tokens.idToken("account0", anaUser, "smalltech", "editor", "nonce-1");
    }

    String identity() {
        return tokens.forAgentCall("account0", anaUser, "smalltech", "editor", "U0SLACK");
    }

    MockHttpServletResponse exchange(String auth, Map<String, String> params) throws Exception {
        var b = post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", TokenExchange.GRANT_TYPE);
        params.forEach((k, v) -> {
            if (v != null) {
                b.param(k, v);
            }
        });
        if (auth != null) {
            b.header("Authorization", auth);
        }
        return mvc.perform(b).andReturn().getResponse();
    }

    MockHttpServletResponse asAccount0(Map<String, String> params) throws Exception {
        return exchange(basic("account0", ACCOUNT0_SECRET), params);
    }

    static Map<String, String> p(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    MockHttpServletResponse toDelegation(String subject) throws Exception {
        return asAccount0(p("subject_token", subject, "subject_token_type", JWT, "requested_token_type", DELEGATION));
    }

    String delegation(String subject) throws Exception {
        MockHttpServletResponse r = toDelegation(subject);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        return json(r).get("access_token").getAsString();
    }

    MockHttpServletResponse forInbox0(String delegation) throws Exception {
        return forInbox0(delegation, READ);
    }

    MockHttpServletResponse forInbox0(String delegation, String scope) throws Exception {
        return asAccount0(p("subject_token", delegation, "subject_token_type", DELEGATION, "audience", "inbox0",
                "scope", scope));
    }

    static JsonObject json(MockHttpServletResponse r) throws Exception {
        return JsonParser.parseString(r.getContentAsString()).getAsJsonObject();
    }

    static void assertError(MockHttpServletResponse r, int status, String error, String description) throws Exception {
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(status);
        JsonObject body = json(r);
        assertThat(body.get("error").getAsString()).isEqualTo(error);
        if (description != null) {
            assertThat(body.get("error_description").getAsString()).isEqualTo(description);
        }
        assertThat(body.has("access_token")).isFalse();
    }

    JWTClaimsSet verified(String token) throws Exception {
        RSAKey key = (RSAKey) JWKSet.parse(mvc.perform(get("/.well-known/jwks.json")).andReturn().getResponse()
                .getContentAsString()).getKeys().get(0);
        SignedJWT jwt = SignedJWT.parse(token);
        assertThat(jwt.verify(new RSASSAVerifier(key))).isTrue();
        return jwt.getJWTClaimsSet();
    }

    // ---- jwt -> delegation ----

    @Test
    void anIdTokenGivesATwelveHourDelegationStoredOnlyAsAHash() throws Exception {
        String id = idToken();
        assertThat(SignedJWT.parse(id).getJWTClaimsSet().getJWTID()).isNotBlank(); // v1.1: ID tokens carry jti
        MockHttpServletResponse r = toDelegation(id);
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getHeader("Cache-Control")).contains("no-store");
        JsonObject body = json(r);
        String token = body.get("access_token").getAsString();
        assertThat(token).startsWith("z0d_").hasSize(4 + 43);
        assertThat(body.get("issued_token_type").getAsString()).isEqualTo(DELEGATION);
        assertThat(body.get("token_type").getAsString()).isEqualTo("N_A");
        assertThat(body.get("expires_in").getAsLong()).isBetween(12 * 3600L - 10, 12 * 3600L);

        var row = jdbc.sql("""
                SELECT client_id, user_id, tenant, source, extract(epoch FROM expires_at - created_at)::bigint, token_hash,
                    subject_jti FROM delegation_grant""").query((rs, i) -> new Object[] {rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getString(4), rs.getLong(5), rs.getBytes(6), rs.getString(7)}).single();
        assertThat(row[0]).isEqualTo("account0");
        assertThat(row[1]).isEqualTo(ana);
        assertThat(row[2]).isEqualTo("smalltech");
        assertThat(row[3]).isEqualTo("id_token");
        assertThat((Long) row[4]).isBetween(12 * 3600L - 10, 12 * 3600L + 10);
        assertThat((byte[]) row[5]).isEqualTo(Secrets.sha256(token));
        assertThat(row[6]).isEqualTo(SignedJWT.parse(id).getJWTClaimsSet().getJWTID());
        assertThat(jdbc.sql("SELECT count(*) FROM delegation_grant WHERE encode(token_hash, 'escape') LIKE ?")
                .param("%" + token.substring(4) + "%").query(Long.class).single()).isZero();
    }

    @Test
    void anIdentityTokenGivesAThirtyMinuteDelegation() throws Exception {
        JsonObject body = json(toDelegation(identity()));
        assertThat(body.get("expires_in").getAsLong()).isBetween(1800L - 10, 1800L);
        assertThat(jdbc.sql("SELECT source FROM delegation_grant").query(String.class).single()).isEqualTo("identity");
    }

    @Test
    void eachSubjectTokenIsExchangedOnce() throws Exception {
        String id = idToken();
        delegation(id);
        assertError(toDelegation(id), 400, "invalid_grant", "The subject token has already been exchanged.");
        assertThat(jdbc.sql("SELECT count(*) FROM delegation_grant").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void anUnlinkedSlackSubjectIsRefused() throws Exception {
        String unlinked = tokens.forUnlinkedSlackUser("account0", "T1", "U9", "x@smalltech.in", "X", "smalltech",
                "viewer");
        MockHttpServletResponse r = toDelegation(unlinked);
        assertError(r, 400, "invalid_grant", null);
        assertThat(json(r).get("error_description").getAsString()).contains("not linked");
        assertError(asAccount0(p("subject_token", unlinked, "subject_token_type", JWT, "audience", "inbox0", "scope",
                READ)), 400, "invalid_grant", null);
        assertThat(jdbc.sql("SELECT count(*) FROM delegation_grant").query(Long.class).single()).isZero();
    }

    @Test
    void aSubjectThatAlreadyCarriesActIsRefused() throws Exception {
        // An identity minted for account0 with inbox0 acting: passing it on (chained delegation) is refused.
        String chained = tokens.mintDelegated(anaUser, "smalltech", "account0", "editor", "inbox0", READ, null, null)
                .token();
        assertError(toDelegation(chained), 400, "invalid_grant",
                "The subject token was issued to an agent acting for the person and cannot be passed on.");
    }

    @Test
    void theSubjectMustBeIssuedToTheAuthenticatedClient() throws Exception {
        String id = idToken(); // aud account0
        assertError(exchange(basic("inbox0", INBOX0_SECRET), p("subject_token", id, "subject_token_type", JWT,
                "requested_token_type", DELEGATION)), 400, "invalid_grant", "The subject token was not issued to inbox0.");
        // A delegation is bound to the client it was issued to.
        String d = delegation(id);
        assertError(exchange(basic("inbox0", INBOX0_SECRET), p("subject_token", d, "subject_token_type", DELEGATION,
                "audience", "account0", "scope", READ)), 400, "invalid_grant",
                "The delegation has expired or was revoked. Sign in again.");
        // Wrong secret, unknown client, no Basic header: 401 invalid_client.
        for (String auth : new String[] {basic("account0", "wrong"), basic("nobody", ACCOUNT0_SECRET), null}) {
            MockHttpServletResponse r = exchange(auth, p("subject_token", idToken(), "subject_token_type", JWT,
                    "requested_token_type", DELEGATION));
            assertError(r, 401, "invalid_client", null);
            assertThat(r.getHeader("WWW-Authenticate")).startsWith("Basic");
        }
    }

    @Test
    void anExpiredForgedOrUnknownKindOfSubjectIsRefused() throws Exception {
        IdentityTokens past = new IdentityTokens(keys, tokens.issuer(),
                Clock.fixed(Instant.now().minusSeconds(3600), ZoneOffset.UTC));
        assertError(toDelegation(past.idToken("account0", anaUser, "smalltech", "editor", "n")), 400, "invalid_grant",
                "The subject token has expired.");
        // Signed by another key / another issuer.
        IdentityTokens stranger = new IdentityTokens(new SigningKeys("", null), tokens.issuer(), Clock.systemUTC());
        assertError(toDelegation(stranger.idToken("account0", anaUser, "smalltech", "editor", "n")), 400,
                "invalid_grant", "The subject token is not a valid Zer0 token.");
        IdentityTokens otherIssuer = new IdentityTokens(keys, "https://evil.example", Clock.systemUTC());
        assertError(toDelegation(otherIssuer.idToken("account0", anaUser, "smalltech", "editor", "n")), 400,
                "invalid_grant", "The subject token is not a valid Zer0 token.");
        assertError(toDelegation("not-a-jwt"), 400, "invalid_grant", null);
        // An ID token without a nonce is neither kind.
        assertError(toDelegation(tokens.idToken("account0", anaUser, "smalltech", "editor", null)), 400,
                "invalid_grant", "The subject token is neither an ID token nor a Zer0 identity token.");
    }

    @Test
    void noRoleOnTheCallingAgentIsRefused() throws Exception {
        String d = delegation(idToken());
        directory.setAgentRole("smalltech", ana, "account0", null);
        assertError(toDelegation(idToken()), 400, "invalid_grant", "ana@smalltech.in has no access to account0 in smalltech.");
        // Re-checked on every exchange: the delegation from before no longer gives identities.
        assertError(forInbox0(d), 400, "invalid_grant", "ana@smalltech.in has no access to account0 in smalltech.");
    }

    // ---- -> identity for another agent ----

    @Test
    void aDelegationGivesAnIdentityForTheTargetWithActScopeAndTargetRoles(CapturedOutput output) throws Exception {
        String d = delegation(identity()); // carries slack_user_id U0SLACK
        MockHttpServletResponse r = forInbox0(d);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        JsonObject body = json(r);
        assertThat(body.get("issued_token_type").getAsString()).isEqualTo(JWT);
        assertThat(body.get("token_type").getAsString()).isEqualTo("N_A");
        assertThat(body.get("scope").getAsString()).isEqualTo(READ);
        assertThat(body.get("expires_in").getAsLong()).isBetween(1L, 300L);
        String token = body.get("access_token").getAsString();
        JWTClaimsSet c = verified(token);
        assertThat(c.getIssuer()).isEqualTo(tokens.issuer());
        assertThat(c.getAudience()).containsExactly("inbox0");
        assertThat(c.getSubject()).isEqualTo(ana);
        assertThat(c.getStringClaim("email")).isEqualTo("ana@smalltech.in");
        assertThat(c.getStringClaim("tenant")).isEqualTo("smalltech");
        assertThat(c.getStringListClaim("roles")).containsExactly("viewer"); // the role for inbox0, not account0
        assertThat(c.getStringClaim("typ")).isEqualTo("zer0-identity");
        assertThat(c.getJSONObjectClaim("act")).isEqualTo(Map.of("sub", "account0"));
        assertThat(c.getStringClaim("scope")).isEqualTo(READ);
        assertThat(c.getBooleanClaim("linked")).isTrue();
        assertThat(c.getStringClaim("slack_user_id")).isEqualTo("U0SLACK");
        assertThat(c.getJWTID()).isNotBlank();
        long life = (c.getExpirationTime().getTime() - c.getIssueTime().getTime()) / 1000;
        assertThat(life).isPositive().isLessThanOrEqualTo(300);
        // A delegation can be used again and again while it lives.
        assertThat(forInbox0(d).getStatus()).isEqualTo(200);
        // One log line per exchange, never the token.
        assertThat(output.getOut()).contains("token_exchange client=account0 sub=" + ana
                + " tenant=smalltech audience=inbox0 scope=inbox0:invoices.read decision=allow reason=identity");
        assertThat(output.getOut()).doesNotContain(d).doesNotContain(token);
    }

    @Test
    void theIdentityNeverOutlivesTheDelegation() throws Exception {
        String d = delegation(idToken());
        Instant soon = Instant.now().plusSeconds(60);
        jdbc.sql("UPDATE delegation_grant SET expires_at = ?").param(OffsetDateTime.ofInstant(soon, ZoneOffset.UTC))
                .update();
        JsonObject body = json(forInbox0(d));
        JWTClaimsSet c = verified(body.get("access_token").getAsString());
        assertThat(c.getExpirationTime().toInstant()).isBeforeOrEqualTo(soon.plusSeconds(1));
        assertThat(c.getExpirationTime().toInstant())
                .isBeforeOrEqualTo(c.getIssueTime().toInstant().plusSeconds(300));
        assertThat(body.get("expires_in").getAsLong()).isLessThanOrEqualTo(60);
    }

    @Test
    void aJwtSubjectCanBeExchangedForAnIdentityDirectly() throws Exception {
        String id = idToken();
        JWTClaimsSet subject = SignedJWT.parse(id).getJWTClaimsSet();
        MockHttpServletResponse r = asAccount0(p("subject_token", id, "subject_token_type", JWT, "audience", "inbox0",
                "scope", READ));
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        JWTClaimsSet c = verified(json(r).get("access_token").getAsString());
        assertThat(c.getAudience()).containsExactly("inbox0");
        assertThat(c.getJSONObjectClaim("act")).isEqualTo(Map.of("sub", "account0"));
        assertThat(c.getExpirationTime()).isBeforeOrEqualTo(subject.getExpirationTime());
        assertThat(c.getClaims()).doesNotContainKeys("nonce", "slack_user_id");
    }

    @Test
    void noRoleOnTheTargetIsRefused() throws Exception {
        String d = delegation(idToken());
        directory.setAgentRole("smalltech", ana, "inbox0", null);
        assertError(forInbox0(d), 400, "invalid_target", "ana@smalltech.in has no access to inbox0 in smalltech.");
    }

    @Test
    void aMissingOrDisabledLinkIsRefused(CapturedOutput output) throws Exception {
        String d = delegation(idToken());
        link(false, READ);
        assertError(forInbox0(d), 400, "invalid_target", LINK_OFF);
        assertThat(output.getOut()).contains("decision=deny reason=link_disabled");
        jdbc.sql("DELETE FROM agent_link").update();
        assertError(forInbox0(d), 400, "invalid_target", LINK_OFF);
        assertThat(output.getOut()).contains("decision=deny reason=no_link");
        // A link in the other direction does not count.
        jdbc.sql("INSERT INTO agent_link (tenant, source_agent, target_agent, scopes, enabled) VALUES "
                + "('smalltech', 'inbox0', 'account0', ?, true)").param(READ).update();
        assertError(forInbox0(d), 400, "invalid_target", LINK_OFF);
        // Enabled again: works at once.
        link(true, READ);
        assertThat(forInbox0(d).getStatus()).isEqualTo(200);
    }

    @Test
    void aScopeNotOnTheLinkIsRefused() throws Exception {
        String d = delegation(idToken());
        assertError(forInbox0(d, "inbox0:mailboxes.read"), 400, "invalid_scope",
                "Scope inbox0:mailboxes.read is not allowed for account0 → inbox0.");
        assertError(forInbox0(d, READ + " inbox0:mailboxes.read"), 400, "invalid_scope",
                "Scope inbox0:mailboxes.read is not allowed for account0 → inbox0.");
        link(true, "");
        assertError(forInbox0(d), 400, "invalid_scope", "Scope inbox0:invoices.read is not allowed for account0 → inbox0.");
        link(true, READ + " inbox0:mailboxes.read");
        assertThat(json(forInbox0(d, READ + " inbox0:mailboxes.read")).get("scope").getAsString())
                .isEqualTo(READ + " inbox0:mailboxes.read");
    }

    // ---- revocation and expiry ----

    @Test
    void aRevokedDelegationStopsWorkingAtOnce() throws Exception {
        String d = delegation(idToken());
        // Another client cannot revoke it (200, nothing happens); unknown tokens: 200.
        for (String[] call : new String[][] {{"inbox0", INBOX0_SECRET, d}, {"account0", ACCOUNT0_SECRET, "z0d_unknown"},
                {"account0", ACCOUNT0_SECRET, "garbage"}}) {
            mvc.perform(post("/oauth2/revoke").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .header("Authorization", basic(call[0], call[1])).param("token", call[2])).andExpect(status().isOk());
        }
        assertThat(forInbox0(d).getStatus()).isEqualTo(200);
        // Revocation needs client authentication and the token in the body.
        mvc.perform(post("/oauth2/revoke").contentType(MediaType.APPLICATION_FORM_URLENCODED).param("token", d))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/oauth2/revoke?token=" + d).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic("account0", ACCOUNT0_SECRET))).andExpect(status().isBadRequest());
        assertThat(forInbox0(d).getStatus()).isEqualTo(200);

        mvc.perform(post("/oauth2/revoke").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic("account0", ACCOUNT0_SECRET)).param("token", d)
                .param("token_type_hint", "access_token")).andExpect(status().isOk());
        assertError(forInbox0(d), 400, "invalid_grant", "The delegation has expired or was revoked. Sign in again.");
        // Revoking again is still 200.
        mvc.perform(post("/oauth2/revoke").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic("account0", ACCOUNT0_SECRET)).param("token", d)).andExpect(status().isOk());
    }

    @Test
    void anExpiredDelegationIsRefusedAndDeletedByTheDailyCleanUp() throws Exception {
        String d = delegation(idToken());
        String live = delegation(identity());
        jdbc.sql("UPDATE delegation_grant SET expires_at = now() - interval '1 second' WHERE token_hash = ?")
                .param(Secrets.sha256(d)).update();
        assertError(forInbox0(d), 400, "invalid_grant", "The delegation has expired or was revoked. Sign in again.");
        assertThat(delegations.purgeExpired()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM delegation_grant").query(Long.class).single()).isEqualTo(1);
        assertThat(forInbox0(live).getStatus()).isEqualTo(200);
    }

    @Test
    void signingOutEverywhereRevokesThePersonsDelegations() throws Exception {
        String d = delegation(idToken());
        IdentityData.Browser browser = IdentityData.signIn(jdbc, ana);
        mvc.perform(post("/logout").cookie(browser.cookie()).param("_csrf", browser.csrf())).andExpect(status().isOk());
        assertError(forInbox0(d), 400, "invalid_grant", "The delegation has expired or was revoked. Sign in again.");
    }

    @Test
    void removingTheMembershipRevokesThatTenantsDelegations() throws Exception {
        String d = delegation(idToken());
        IdentityData.tenant(jdbc, "acme", "Acme");
        IdentityData.member(jdbc, "acme", ana, "member");
        IdentityData.role(jdbc, "acme", ana, "account0", "viewer");
        String other = delegation(tokens.idToken("account0", anaUser, "acme", "viewer", "n2"));
        directory.removeMember("smalltech", ana);
        assertThat(jdbc.sql("SELECT count(*) FROM delegation_grant WHERE tenant = 'smalltech' AND revoked_at IS NOT NULL")
                .query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM delegation_grant WHERE tenant = 'acme' AND revoked_at IS NULL")
                .query(Long.class).single()).isEqualTo(1);
        assertError(forInbox0(d), 400, "invalid_grant", "The delegation has expired or was revoked. Sign in again.");
        assertThat(other).startsWith("z0d_");
    }

    // ---- request rules ----

    @Test
    void parametersInTheQueryAreRefused() throws Exception {
        String id = idToken();
        MockHttpServletResponse r = mvc.perform(post("/oauth2/token?subject_token=" + id)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).header("Authorization", basic("account0", ACCOUNT0_SECRET))
                .param("grant_type", TokenExchange.GRANT_TYPE).param("subject_token_type", JWT)
                .param("requested_token_type", DELEGATION)).andReturn().getResponse();
        assertError(r, 400, "invalid_request", "parameters must be sent in the request body");
        r = mvc.perform(post("/oauth2/token?audience=inbox0").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic("account0", ACCOUNT0_SECRET)).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", id).param("subject_token_type", JWT).param("scope", READ)).andReturn().getResponse();
        assertError(r, 400, "invalid_request", null);
        // The subject was not used up by the refused requests.
        assertThat(toDelegation(id).getStatus()).isEqualTo(200);
    }

    @Test
    void clientSecretPostIsRefused() throws Exception {
        MockHttpServletResponse r = mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", TokenExchange.GRANT_TYPE).param("subject_token", idToken())
                .param("subject_token_type", JWT).param("requested_token_type", DELEGATION)
                .param("client_id", "account0").param("client_secret", ACCOUNT0_SECRET)).andReturn().getResponse();
        assertError(r, 401, "invalid_client", null);
        // Not even next to a valid Basic header.
        r = mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic("account0", ACCOUNT0_SECRET)).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", idToken()).param("subject_token_type", JWT)
                .param("requested_token_type", DELEGATION).param("client_secret", ACCOUNT0_SECRET)).andReturn()
                .getResponse();
        assertError(r, 401, "invalid_client", null);
        assertThat(jdbc.sql("SELECT count(*) FROM delegation_grant").query(Long.class).single()).isZero();
    }

    @Test
    void missingRepeatedOrMismatchedParametersAreInvalidRequests() throws Exception {
        String id = idToken();
        assertError(asAccount0(p("subject_token_type", JWT, "requested_token_type", DELEGATION)), 400, "invalid_request",
                "subject_token is required.");
        assertError(asAccount0(p("subject_token", id, "requested_token_type", DELEGATION)), 400, "invalid_request",
                "subject_token_type is required.");
        assertError(asAccount0(p("subject_token", id, "subject_token_type", "urn:x")), 400, "invalid_request", null);
        assertError(asAccount0(p("subject_token", id, "subject_token_type", JWT, "requested_token_type", DELEGATION,
                "audience", "inbox0")), 400, "invalid_request", "audience is not allowed when requesting a delegation.");
        assertError(asAccount0(p("subject_token", id, "subject_token_type", JWT, "scope", READ)), 400,
                "invalid_request", "audience is required to get an identity.");
        assertError(asAccount0(p("subject_token", id, "subject_token_type", JWT, "audience", "inbox0")), 400,
                "invalid_request", "scope is required to get an identity.");
        String d = delegation(id);
        assertError(asAccount0(p("subject_token", d, "subject_token_type", DELEGATION, "requested_token_type",
                DELEGATION)), 400, "invalid_request", "A delegation cannot be exchanged for another delegation.");
        MockHttpServletResponse r = mvc.perform(post("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", basic("account0", ACCOUNT0_SECRET)).param("grant_type", TokenExchange.GRANT_TYPE)
                .param("subject_token", d).param("subject_token_type", DELEGATION).param("audience", "inbox0", "other")
                .param("scope", READ)).andReturn().getResponse();
        assertError(r, 400, "invalid_request", "audience is repeated.");
        // An audience that is the caller itself or not an agent name has no link.
        assertError(asAccount0(p("subject_token", d, "subject_token_type", DELEGATION, "audience", "account0", "scope",
                READ)), 400, "invalid_target", "account0 is not allowed to call account0 in smalltech. Ask a Zer0 admin "
                + "to enable the agent link.");
    }

    @Test
    void discoveryAnnouncesTheExchangeAndRevocation() throws Exception {
        JsonObject d = json(mvc.perform(get("/.well-known/openid-configuration")).andExpect(status().isOk()).andReturn()
                .getResponse());
        assertThat(d.get("revocation_endpoint").getAsString()).isEqualTo(tokens.issuer() + "/oauth2/revoke");
        assertThat(d.get("grant_types_supported").toString())
                .isEqualTo("[\"authorization_code\",\"refresh_token\",\"urn:ietf:params:oauth:grant-type:token-exchange\"]");
        // SMA-225: Claude's MCP clients are public clients (none); the agents keep client_secret_basic.
        assertThat(d.get("token_endpoint_auth_methods_supported").toString())
                .isEqualTo("[\"client_secret_basic\",\"none\"]");
    }
}
