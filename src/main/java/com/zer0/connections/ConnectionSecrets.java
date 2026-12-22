package com.zer0.connections;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Encryption of the secrets Zer0 holds for connections: AES-256-GCM under ZER0_GOOGLE_CONNECTIONS_KEY (base64, 32
 * bytes). Blob = version byte 1, 12-byte IV, ciphertext with its 16-byte tag. The associated data names whose secret it
 * is (Google: {@code google_connection:<tenant>:<user>}; Trello: {@code tenant_connection:trello:<tenant>}), so a row
 * cannot be moved to someone else. Without the key, these connections are off.
 */
@Component
public class ConnectionSecrets {

    private static final int IV_BYTES = 12;
    private static final byte VERSION = 1;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public ConnectionSecrets(@Value("${zer0.google-connections.key:}") String key) {
        this.key = parse(key);
    }

    private static SecretKeySpec parse(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(key.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("ZER0_GOOGLE_CONNECTIONS_KEY is not base64");
        }
        if (raw.length != 32) {
            throw new IllegalStateException("ZER0_GOOGLE_CONNECTIONS_KEY must be 32 bytes (base64)");
        }
        return new SecretKeySpec(raw, "AES");
    }

    /** Whether there is an encryption key. */
    public boolean configured() {
        return key != null;
    }

    public byte[] encrypt(String plain, String associatedData) {
        requireKey();
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            c.updateAAD(associatedData.getBytes(StandardCharsets.UTF_8));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(1 + IV_BYTES + ct.length).put(VERSION).put(iv).put(ct).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("could not encrypt", e);
        }
    }

    /** The plain text; IllegalStateException when the blob is not ours, was moved, or the key changed. */
    public String decrypt(byte[] blob, String associatedData) {
        requireKey();
        try {
            if (blob == null || blob.length < 1 + IV_BYTES + 16 || blob[0] != VERSION) {
                throw new IllegalStateException("unknown format");
            }
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, blob, 1, IV_BYTES));
            c.updateAAD(associatedData.getBytes(StandardCharsets.UTF_8));
            return new String(c.doFinal(blob, 1 + IV_BYTES, blob.length - 1 - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("could not decrypt", e);
        }
    }

    private void requireKey() {
        if (key == null) {
            throw new IllegalStateException("ZER0_GOOGLE_CONNECTIONS_KEY is not set");
        }
    }
}
