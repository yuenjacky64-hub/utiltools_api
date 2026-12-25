package com.example.utiltools.crypto.dto;

/**
 * Deterministic RFC 9562 UUIDv3 result.
 *
 * <p>{@code canonical} is always the lowercase {@code 8-4-4-4-12} form, {@code compact} is the same 32
 * hex digits with the dashes removed (derived from {@code canonical}, never independently), and
 * {@code version} is the literal {@code "V3"}.
 */
public record UuidV3Response(
        String canonical,
        String compact,
        String version
) {}
