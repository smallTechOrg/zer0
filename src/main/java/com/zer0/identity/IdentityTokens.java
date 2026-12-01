package com.zer0.identity;

import com.nimbusds.jwt.JWTClaimsSet;
import com.zer0.config.Zer0Properties;
import com.zer0.identity.Directory.AppUser;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The tokens of the identity contract, signed RS256 with {@link SigningKeys}: the X-Zer0-Identity JWT sent with
 * every agent tool call (section A) and the ID token of the agents' web sign-in (section B). Both live 300 s. Only
 * the section A token carries {@code typ: "zer0-identity"}: agents use it to keep one kind from being accepted as
 * the other, so an ID token must not carry it.
 */
@Component
public class IdentityTokens {

    public static final String HEADER = "X-Zer0-Identity";
    public static final String TYP = "zer0-identity";
    public static final Duration LIFETIME = Duration.ofSeconds(300);

    private final SigningKeys keys;
    private final String issuer;
    private final Clock clock;

    @Autowired
    public IdentityTokens(SigningKeys keys, Zer0Properties props) {
        this(keys, props.identity().issuer(), Clock.systemUTC());
    }

    public IdentityTokens(SigningKeys keys, String issuer, Clock clock) {
        this.keys = keys;
        this.issuer = issuer;
        this.clock = clock;
    }

    public String issuer() {
        return issuer;
    }

    /** Section A: who is asking, for one call to {@code agent}. {@code slackUserId} may be null. */
    public String forAgentCall(String agent, AppUser user, String tenant, String role, String slackUserId) {
        JWTClaimsSet.Builder b = base(agent, user.id(), user.email(), user.name(), tenant, role).claim("linked", true);
        if (slackUserId != null) {
            b.claim("slack_user_id", slackUserId);
        }
        return keys.sign(b.build());
    }

    /**
     * Section A for a Slack user not linked to a Zer0 account yet, who gets the tenant's default member roles because
     * their Slack email is in the tenant's domain: {@code sub} is {@code slack:<team>:<user>} (never anyone's Zer0
     * id), {@code linked: false}, no {@code email} (the Slack profile email is not a verified identity; it is in
     * {@code slack_email} for display only).
     */
    public String forUnlinkedSlackUser(String agent, String teamId, String slackUserId, String email, String name,
            String tenant, String role) {
        return keys.sign(base(agent, "slack:" + teamId + ":" + slackUserId, null, name, tenant, role)
                .claim("linked", false).claim("slack_user_id", slackUserId).claim("slack_email", email).build());
    }

    /** Section B: the ID token for an agent's web sign-in. */
    public String idToken(String clientId, AppUser user, String tenant, String role, String nonce) {
        JWTClaimsSet.Builder b = base(clientId, user.id(), user.email(), user.name(), tenant, role)
                .claim("typ", null) // an ID token is not an identity token (contract section B)
                .claim("email_verified", user.signedIn());
        if (user.picture() != null) {
            b.claim("picture", user.picture());
        }
        if (nonce != null) {
            b.claim("nonce", nonce);
        }
        return keys.sign(b.build());
    }

    private JWTClaimsSet.Builder base(String audience, String subject, String email, String name, String tenant,
            String role) {
        Instant now = clock.instant();
        JWTClaimsSet.Builder b = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .subject(subject)
                .claim("email", email) // null (unlinked Slack user) leaves the claim out
                .claim("tenant", tenant)
                .claim("roles", role == null ? List.of() : List.of(role))
                .claim("typ", TYP)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(LIFETIME)))
                .jwtID(Secrets.token(16));
        if (name != null) {
            b.claim("name", name);
        }
        return b;
    }
}
