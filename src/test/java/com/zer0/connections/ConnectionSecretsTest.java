package com.zer0.connections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zer0.support.FakeTrello;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * SMA-219: the AES-256-GCM code shared by Google and Trello connections (Google rows written before the extraction
 * still decrypt), and the Trello HTTP client against a fake Trello (key and token only in the Authorization header,
 * Trello's short refusal kept, everything else "unavailable").
 */
class ConnectionSecretsTest {

    static final byte[] RAW = new byte[32];

    static {
        new SecureRandom().nextBytes(RAW);
    }

    static final String KEY = Base64.getEncoder().encodeToString(RAW);
    static final FakeTrello TRELLO = start();

    static FakeTrello start() {
        try {
            return new FakeTrello();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        TRELLO.close();
    }

    @BeforeEach
    void reset() {
        TRELLO.reset();
    }

    final ConnectionSecrets secrets = new ConnectionSecrets(KEY);

    /** GoogleConnections.encrypt as it was before ConnectionSecrets existed (V15 rows), copied verbatim. */
    static byte[] oldGoogleEncrypt(String plain, String tenant, String userId) throws Exception {
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(RAW, "AES"), new GCMParameterSpec(128, iv));
        c.updateAAD(("google_connection:" + tenant + ":" + userId).getBytes(StandardCharsets.UTF_8));
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return ByteBuffer.allocate(1 + 12 + ct.length).put((byte) 1).put(iv).put(ct).array();
    }

    @Test
    void googleRowsWrittenByTheOldCodeStillDecrypt() throws Exception {
        GoogleConnections google = new GoogleConnections(null, null, secrets);
        byte[] old = oldGoogleEncrypt("1//refresh-token", "smalltech", "u_ana");
        assertThat(google.decrypt(old, "smalltech", "u_ana")).isEqualTo("1//refresh-token");
        // and what the new code writes is the same format the old code read
        byte[] fresh = google.encrypt("1//refresh-token", "smalltech", "u_ana");
        assertThat(fresh[0]).isEqualTo((byte) 1);
        assertThat(fresh).hasSize(old.length);
        assertThatThrownBy(() -> google.decrypt(old, "smalltech", "u_bob")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Google connection");
    }

    @Test
    void roundTripAndTheAssociatedDataBindsTheRow() {
        byte[] blob = secrets.encrypt("{\"key\":\"k\",\"token\":\"t\"}", TrelloConnections.aad("smalltech"));
        assertThat(TrelloConnections.aad("smalltech")).isEqualTo("tenant_connection:trello:smalltech");
        assertThat(secrets.decrypt(blob, TrelloConnections.aad("smalltech"))).isEqualTo("{\"key\":\"k\",\"token\":\"t\"}");
        assertThat(new String(blob, StandardCharsets.ISO_8859_1)).doesNotContain("token");
        assertThatThrownBy(() -> secrets.decrypt(blob, TrelloConnections.aad("acme")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ConnectionSecrets(Base64.getEncoder().encodeToString(new byte[32]))
                .decrypt(blob, TrelloConnections.aad("smalltech"))).isInstanceOf(IllegalStateException.class);
        byte[] tampered = blob.clone();
        tampered[tampered.length - 1] ^= 1;
        assertThatThrownBy(() -> secrets.decrypt(tampered, TrelloConnections.aad("smalltech")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void withoutAKeyNothingIsConfiguredAndABadKeyStopsStartup() {
        ConnectionSecrets none = new ConnectionSecrets("");
        assertThat(none.configured()).isFalse();
        assertThatThrownBy(() -> none.encrypt("x", "a")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ConnectionSecrets("not base64!")).hasMessageContaining("not base64");
        assertThatThrownBy(() -> new ConnectionSecrets(Base64.getEncoder().encodeToString(new byte[16])))
                .hasMessageContaining("32 bytes");
    }

    // ---- the Trello client ----

    @Test
    void theClientSendsKeyAndTokenOnlyInTheHeaderAndReadsMemberAndExpiry() {
        HttpTrelloApi api = new HttpTrelloApi(TRELLO.base());
        TrelloApi.Member m = api.me(FakeTrello.KEY, FakeTrello.TOKEN);
        assertThat(m.id()).isEqualTo(FakeTrello.MEMBER_ID);
        assertThat(m.username()).isEqualTo(FakeTrello.USERNAME);
        assertThat(api.tokenExpiry(FakeTrello.KEY, FakeTrello.TOKEN)).isEmpty();
        TRELLO.expires = "2027-01-02T03:04:05.000Z";
        assertThat(api.tokenExpiry(FakeTrello.KEY, FakeTrello.TOKEN)).contains(Instant.parse("2027-01-02T03:04:05Z"));
        assertThat(TRELLO.requests.get(0)).isEqualTo("/1/members/me?fields=id,username,fullName");
        assertThat(TRELLO.requests).allSatisfy(r -> assertThat(r).doesNotContain(FakeTrello.KEY).doesNotContain("key="));
        assertThat(TRELLO.requests.get(1)).isEqualTo("/1/tokens/" + FakeTrello.TOKEN + "?fields=dateExpires");
    }

    @Test
    void a401KeepsTrellosShortReasonAndOtherFailuresAreUnavailable() {
        HttpTrelloApi api = new HttpTrelloApi(TRELLO.base());
        assertThatThrownBy(() -> api.me("ffffffffffffffffffffffffffffffff", FakeTrello.TOKEN))
                .isInstanceOfSatisfying(TrelloApi.Refused.class, e -> {
                    assertThat(e.status).isEqualTo(401);
                    assertThat(e.reason).isEqualTo("invalid key");
                    assertThat(e.getMessage()).doesNotContain(FakeTrello.TOKEN);
                });
        assertThatThrownBy(() -> api.me(FakeTrello.KEY, "ATTA" + "9".repeat(64)))
                .isInstanceOfSatisfying(TrelloApi.Refused.class, e -> assertThat(e.reason).isEqualTo("invalid token"));
        TRELLO.forceStatus = 503;
        TRELLO.forceBody = "down";
        assertThatThrownBy(() -> api.me(FakeTrello.KEY, FakeTrello.TOKEN)).isInstanceOf(TrelloApi.Unavailable.class)
                .hasMessageContaining("HTTP 503");
        TRELLO.forceStatus = 429;
        assertThatThrownBy(() -> api.me(FakeTrello.KEY, FakeTrello.TOKEN)).isInstanceOf(TrelloApi.Unavailable.class);
        assertThatThrownBy(() -> new HttpTrelloApi("http://127.0.0.1:1/1").me(FakeTrello.KEY, FakeTrello.TOKEN))
                .isInstanceOf(TrelloApi.Unavailable.class).hasMessageContaining("could not be reached");
    }

    @Test
    void theRefusalTextNeverCarriesTheSecretsOrMarkup() {
        assertThat(HttpTrelloApi.reason("expired token", 401, FakeTrello.KEY, FakeTrello.TOKEN)).isEqualTo("expired token");
        assertThat(HttpTrelloApi.reason("invalid token " + FakeTrello.TOKEN, 401, FakeTrello.KEY, FakeTrello.TOKEN))
                .isEqualTo("invalid token");
        assertThat(HttpTrelloApi.reason("bad <script>x</script> " + FakeTrello.TOKEN.substring(0, 40), 401, FakeTrello.KEY,
                FakeTrello.TOKEN))
                .isEqualTo("bad script x script");
        assertThat(HttpTrelloApi.reason("", 401, FakeTrello.KEY, FakeTrello.TOKEN)).isEqualTo("HTTP 401");
        assertThat(HttpTrelloApi.reason("word ".repeat(40), 401, FakeTrello.KEY, FakeTrello.TOKEN)).hasSizeLessThanOrEqualTo(80);
    }
}
