package com.example.utiltools.crypto.dto;

/**
 * Bounded random bytes: {@code length} random bytes rendered as {@code value} in {@code encoding}.
 *
 * <p>{@code length} is the number of bytes drawn from the service's single {@link java.security.SecureRandom}
 * and not the encoded string length ({@code HEX} renders {@code 2 * length} characters, {@code BASE64} and
 * {@code BASE64URL} render {@code ceil(length / 3) * 4} characters, the latter without {@code =} padding).
 * {@code encoding} always echoes the canonical uppercase token ({@code HEX}, {@code BASE64} or
 * {@code BASE64URL}), never the caller's casing.
 */
public record RandomResponse(String encoding, int length, String value) {
}
