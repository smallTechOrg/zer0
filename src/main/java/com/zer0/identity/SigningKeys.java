package com.zer0.identity;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.zer0.config.Zer0Properties;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The RSA key that signs every token Zer0 issues (RS256), from ZER0_SIGNING_KEY (PKCS#8 PEM) and
 * ZER0_SIGNING_KEY_ID. Without a configured key an ephemeral one is generated, with a loud warning: tokens then
 * stop verifying after every restart, which is only acceptable in development.
 */
@Component
public class SigningKeys {

    private static final Logger log = LoggerFactory.getLogger(SigningKeys.class);

    private final RSAKey key;
    private final RSASSASigner signer;
    private final boolean ephemeral;

    @Autowired
    public SigningKeys(Zer0Properties props) {
        this(props.identity().signingKey(), props.identity().signingKeyId(), props.identity().issuer());
    }

    public SigningKeys(String pem, String keyId) {
        this(pem, keyId, "http://localhost");
    }

    /**
     * An ephemeral key is allowed only when the issuer is local (localhost / 127.0.0.1: development and tests);
     * anywhere else a missing ZER0_SIGNING_KEY stops the start.
     */
    public SigningKeys(String pem, String keyId, String issuer) {
        try {
            if ((pem == null || pem.isBlank()) && !local(issuer)) {
                throw new IllegalStateException("ZER0_SIGNING_KEY is required when ZER0_PUBLIC_URL (" + issuer
                        + ") is not localhost: ephemeral signing keys are for local development only");
            }
            if (pem == null || pem.isBlank()) {
                this.key = new RSAKeyGenerator(2048).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256)
                        .keyIDFromThumbprint(true).generate();
                this.ephemeral = true;
                log.warn("!!! ZER0_SIGNING_KEY is not set: signing with an EPHEMERAL key (kid {}). Tokens issued now "
                        + "stop verifying after a restart. Set ZER0_SIGNING_KEY in production. !!!", key.getKeyID());
            } else {
                this.key = parse(pem, keyId);
                this.ephemeral = false;
                log.info("Signing tokens with key {}", key.getKeyID());
            }
            this.signer = new RSASSASigner(key);
        } catch (JOSEException e) {
            throw new IllegalStateException("signing key could not be loaded: " + e.getMessage());
        }
    }

    static boolean local(String issuer) {
        try {
            String host = java.net.URI.create(issuer).getHost();
            return host != null && (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]"));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static RSAKey parse(String pem, String keyId) throws JOSEException {
        String text = pem.replace("\\n", "\n").strip();
        if (text.contains("BEGIN RSA PRIVATE KEY")) {
            throw new IllegalStateException("ZER0_SIGNING_KEY is a PKCS#1 key; give a PKCS#8 one (BEGIN PRIVATE KEY), "
                    + "e.g. openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048");
        }
        String base64 = text.replaceAll("-----(BEGIN|END) PRIVATE KEY-----", "").replaceAll("\\s", "");
        try {
            KeyFactory kf = KeyFactory.getInstance("RSA");
            RSAPrivateCrtKey priv = (RSAPrivateCrtKey) kf.generatePrivate(
                    new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
            RSAPublicKey pub = (RSAPublicKey) kf.generatePublic(
                    new RSAPublicKeySpec(priv.getModulus(), priv.getPublicExponent()));
            if (priv.getModulus().bitLength() < 2048) {
                throw new IllegalStateException("ZER0_SIGNING_KEY must be at least 2048 bits");
            }
            RSAKey.Builder b = new RSAKey.Builder(pub).privateKey(priv).keyUse(KeyUse.SIGNATURE)
                    .algorithm(JWSAlgorithm.RS256);
            if (keyId != null && !keyId.isBlank()) {
                b.keyID(keyId.strip());
            } else {
                b.keyIDFromThumbprint();
            }
            return b.build();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            // Never echo the key material.
            throw new IllegalStateException("ZER0_SIGNING_KEY is not a PKCS#8 RSA private key in PEM ("
                    + e.getClass().getSimpleName() + ")");
        }
    }

    public boolean ephemeral() {
        return ephemeral;
    }

    public String keyId() {
        return key.getKeyID();
    }

    /** Signs the claims as an RS256 JWT with this key's kid. */
    public String sign(JWTClaimsSet claims) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID())
                    .type(JOSEObjectType.JWT).build(), claims);
            jwt.sign(signer);
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException("token could not be signed: " + e.getMessage());
        }
    }

    /** The public JWK Set, as served at /.well-known/jwks.json. */
    public Map<String, Object> jwks() {
        return new JWKSet(key.toPublicJWK()).toJSONObject(true);
    }

    /** The public key, for tests and self-checks. */
    public RSAKey publicKey() {
        return key.toPublicJWK();
    }
}
