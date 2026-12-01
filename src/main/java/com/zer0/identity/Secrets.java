package com.zer0.identity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/** Random tokens, digests and constant-time comparison. Nothing here ever logs a value. */
public final class Secrets {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] ID_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789".toCharArray();

    private Secrets() {}

    /** A URL-safe random token with {@code bytes} bytes of entropy. */
    public static String token(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** A user id: {@code u_} and 20 random lower-case letters and digits (about 103 bits). */
    public static String userId() {
        StringBuilder sb = new StringBuilder("u_");
        for (int i = 0; i < 20; i++) {
            sb.append(ID_CHARS[RANDOM.nextInt(ID_CHARS.length)]);
        }
        return sb.toString();
    }

    public static byte[] sha256(String s) {
        return sha256(s.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available");
        }
    }

    /** Compares two strings in time that depends on neither content nor length (digests are compared). */
    public static boolean equal(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(sha256(a), sha256(b));
    }

    /** True when {@code secret} hashes to {@code hash}; constant time. A null hash never matches. */
    public static boolean matches(byte[] hash, String secret) {
        byte[] candidate = sha256(secret == null ? "" : secret);
        byte[] expected = hash == null ? new byte[candidate.length] : hash;
        return MessageDigest.isEqual(expected, candidate) && hash != null && secret != null;
    }

    /** PKCS S256: BASE64URL(SHA-256(ASCII(verifier))). */
    public static String s256(String verifier) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
    }
}
