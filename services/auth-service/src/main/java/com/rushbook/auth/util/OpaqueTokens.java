package com.rushbook.auth.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Opaque refresh tokens: random bytes with no meaning, unlike a JWT. The server finds them by their hash.
 */
public final class OpaqueTokens {

    /** 32 bytes = 256 bits of randomness: guessing one is hopeless, so no slow hash is needed. */
    static final int TOKEN_BYTES = 32;

    private static final SecureRandom RANDOM = new SecureRandom();

    private OpaqueTokens() {
    }

    /**
     * A new token: 32 random bytes as URL-safe Base64 without padding (43 characters).
     */
    public static String generate() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);   // SecureRandom: java.util.Random is predictable from a few outputs
        // URL-safe alphabet ('-' and '_' instead of '+' and '/'), no trailing '=': safe in JSON, URLs, headers
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * SHA-256 of the token's UTF-8 bytes (32 bytes): what the database stores and looks up.
     *
     * <p>Why SHA-256 and not BCrypt like passwords? A password is short and guessable, so its hash must be slow.
     * This token is 256 random bits: nobody can guess it, fast or slow. A fast, deterministic hash also lets us
     * find the row with one indexed {@code WHERE token_hash = ?} (BCrypt's random salt would make that impossible).
     */
    public static byte[] sha256(String token) {
        try {
            // New instance per call: MessageDigest keeps internal state and is not thread-safe
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {   // every JVM must ship SHA-256; this cannot happen
            throw new IllegalStateException("SHA-256 is missing from this JVM", e);
        }
    }
}
