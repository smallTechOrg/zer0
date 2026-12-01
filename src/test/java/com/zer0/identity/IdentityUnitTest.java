package com.zer0.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

class IdentityUnitTest {

    static String pem(int bits) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(bits);
        String b64 = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(g.generateKeyPair().getPrivate().getEncoded());
        return "-----BEGIN PRIVATE KEY-----\n" + b64 + "\n-----END PRIVATE KEY-----\n";
    }

    @Test
    void aConfiguredPkcs8KeySignsWithItsKeyIdAndSurvivesEscapedNewlines() throws Exception {
        String pem = pem(2048);
        SigningKeys keys = new SigningKeys(pem.replace("\n", "\\n"), "zer0-2026-12");
        assertThat(keys.ephemeral()).isFalse();
        assertThat(keys.keyId()).isEqualTo("zer0-2026-12");
        String token = keys.sign(new JWTClaimsSet.Builder().subject("u_x").build());
        SignedJWT jwt = SignedJWT.parse(token);
        assertThat(jwt.getHeader().getKeyID()).isEqualTo("zer0-2026-12");
        assertThat(jwt.verify(new RSASSAVerifier(keys.publicKey()))).isTrue();
        assertThat(keys.jwks().toString()).doesNotContain("\"d\"").contains("zer0-2026-12");
        // Same key, no id given: the thumbprint, stable across restarts.
        assertThat(new SigningKeys(pem, "").keyId()).isEqualTo(new SigningKeys(pem, null).keyId());
    }

    @Test
    void aBadOrWeakKeyIsRefusedWithoutEchoingIt() throws Exception {
        assertThatThrownBy(() -> new SigningKeys("-----BEGIN PRIVATE KEY-----\nAAAAsecretish\n-----END PRIVATE KEY-----", null))
                .hasMessageNotContaining("secretish").hasMessageContaining("PKCS#8");
        assertThatThrownBy(() -> new SigningKeys("-----BEGIN RSA PRIVATE KEY-----\nabc\n-----END RSA PRIVATE KEY-----", null))
                .hasMessageContaining("PKCS#1");
        assertThatThrownBy(() -> new SigningKeys(pem(1024), null)).hasMessageContaining("2048");
        assertThat(new SigningKeys("", null).ephemeral()).isTrue();
    }

    @Test
    void agentCallTokensCarryTheContractClaims() throws Exception {
        SigningKeys keys = new SigningKeys("", null);
        Instant now = Instant.parse("2026-12-01T10:00:00Z");
        IdentityTokens tokens = new IdentityTokens(keys, "https://zer0.example", Clock.fixed(now, ZoneOffset.UTC));
        var user = new Directory.AppUser("u_abc", "g1", "a@smalltech.in", null, null, null);
        JWTClaimsSet c = SignedJWT.parse(tokens.forAgentCall("sales0", user, "smalltech", "viewer", null)).getJWTClaimsSet();
        assertThat(c.getAudience()).containsExactly("sales0");
        assertThat(c.getIssuer()).isEqualTo("https://zer0.example");
        assertThat(c.getStringListClaim("roles")).containsExactly("viewer");
        assertThat(c.getClaims()).doesNotContainKeys("slack_user_id", "name", "nonce");
        assertThat(c.getExpirationTime().toInstant()).isEqualTo(now.plusSeconds(300));
        assertThat(c.getIssueTime().toInstant()).isEqualTo(now);
    }

    @Test
    void secretsCompareInConstantTimeAndPkceIsS256() {
        // RFC 7636 appendix B.
        assertThat(Secrets.s256("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
                .isEqualTo("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM");
        assertThat(Secrets.equal("a", "a")).isTrue();
        assertThat(Secrets.equal("a", "b")).isFalse();
        assertThat(Secrets.equal(null, "a")).isFalse();
        assertThat(Secrets.matches(Secrets.sha256("s"), "s")).isTrue();
        assertThat(Secrets.matches(null, "s")).isFalse();
        assertThat(Secrets.matches(Secrets.sha256("s"), null)).isFalse();
        assertThat(Secrets.userId()).matches("u_[a-z0-9]{20}");
        assertThat(Secrets.token(32)).hasSize(43).doesNotContain("+", "/", "=");
    }

    @Test
    void rolesAreOrdered() {
        assertThat(Roles.atLeast("editor", "viewer")).isTrue();
        assertThat(Roles.atLeast("viewer", "editor")).isFalse();
        assertThat(Roles.atLeast("admin", "admin")).isTrue();
        assertThat(Roles.atLeast(null, "viewer")).isFalse();
        assertThat(Roles.atLeast("owner", "viewer")).isFalse();
        assertThat(Roles.validSlug("smalltech")).isTrue();
        assertThat(Roles.validSlug("Small")).isFalse();
        assertThat(Roles.validSlug("a")).isFalse();
    }

    @Test
    void clientRegistrySettingAndRedirectUris() {
        var parsed = OidcClients.parse(" sales0=https://s/cb  http://localhost:8080/cb ; tools0=https://t/cb|https://t2/cb;"
                + "bad=http://evil.example/cb;frag=https://x/cb#y;user=https://u:p@x/cb;Upper Case=https://x/cb;noeq");
        assertThat(parsed.keySet()).containsExactly("sales0", "tools0");
        assertThat(parsed.get("sales0")).containsExactly("https://s/cb", "http://localhost:8080/cb");
        assertThat(parsed.get("tools0")).containsExactly("https://t/cb", "https://t2/cb");
        assertThat(OidcClients.validRedirectUri("https://sales0.smalltech.in/auth/zer0/callback")).isTrue();
        for (String bad : List.of("http://sales0.smalltech.in/cb", "javascript:alert(1)", "/relative", "https://x/cb#f",
                "https:///nohost", "ftp://x/cb")) {
            assertThat(OidcClients.validRedirectUri(bad)).as(bad).isFalse();
        }
    }

    @Test
    void returnToStaysOnZer0() {
        assertThat(WebSessions.safeReturnTo("/oauth2/authorize?x=1")).isEqualTo("/oauth2/authorize?x=1");
        for (String bad : new String[] {null, "", "https://evil", "//evil", "/\\evil", "evil", "/a\r\nSet-Cookie: x",
                "/a\\b"}) {
            assertThat(WebSessions.safeReturnTo(bad)).as(String.valueOf(bad)).isEqualTo("/me");
        }
    }

    /** Review finding 5: ephemeral keys only for local development and tests. */
    @Test
    void anEphemeralKeyIsRefusedForAPublicIssuer() throws Exception {
        assertThatThrownBy(() -> new SigningKeys("", null, "https://zer0-870371939888.us-central1.run.app"))
                .hasMessageContaining("ZER0_SIGNING_KEY");
        assertThat(new SigningKeys("", null, "http://localhost:8090").ephemeral()).isTrue();
        assertThat(new SigningKeys("", null, "http://127.0.0.1:8090").ephemeral()).isTrue();
        assertThat(new SigningKeys(pem(2048), null, "https://zer0.example").ephemeral()).isFalse();
    }
}
