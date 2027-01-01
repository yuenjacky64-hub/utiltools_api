package com.example.utiltools.crypto.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * RFC 9562 UUIDv5 (SHA-1 name-based) derivation request.
 *
 * <p>{@code namespace} accepts the canonical {@code 8-4-4-4-12} form or the compact 32-hex form,
 * case-insensitively; the service trims surrounding whitespace before parsing, so {@code " ... "} is
 * accepted while a malformed value is a {@code BAD_REQUEST} from the service guard. The namespace
 * bound (64 UTF-16 code units) is enforced on the raw, untrimmed value as received — an over-limit
 * namespace is a {@code VALIDATION_ERROR} and is never journalled. {@code name} is
 * hashed exactly as received — never trimmed and never Unicode-normalised — because trimming would make
 * {@code "a"} and {@code "a "} collide silently; the upper bound (8192 UTF-16 code units) is enforced
 * both here and by the service guard.
 */
@Schema(description = "RFC 9562 UUIDv5 derivation request")
public record UuidV5Request(
        @Schema(description = "Namespace UUID, canonical 8-4-4-4-12 or compact 32-hex, case-insensitive, "
                + "at most 64 characters",
                example = "6ba7b810-9dad-11d1-80b4-00c04fd430c8")
        @NotBlank(message = "namespace must not be blank")
        @Size(max = 64, message = "namespace must be at most 64 characters")
        String namespace,
        @Schema(description = "Raw UTF-8 name hashed as received (no trimming, no normalisation)",
                example = "www.example.com")
        @NotBlank(message = "name must not be blank")
        @Size(max = 8192, message = "name must be at most 8192 characters")
        String name
) {}
