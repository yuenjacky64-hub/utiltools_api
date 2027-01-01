package com.example.utiltools.crypto.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record HashRequest(
        @NotBlank(message = "algorithm is required (e.g., SHA-256, SHA-512, MD5)")
        @Pattern(regexp = "(?i)^(SHA-224|SHA224|SHA-256|SHA-384|SHA-512/224|SHA512/224|SHA-512/256|SHA512/256|SHA-512|SHA-1|MD5|SHA384|SHA3-256|SHA3-384|SHA3-512)$",
                message = "Unsupported hash algorithm. Supported: SHA-224, SHA-256, SHA-384, SHA-512, SHA-512/224, SHA-512/256, SHA3-256, SHA3-384, SHA3-512, MD5, SHA-1")
        String algorithm,
        @NotBlank(message = "content to hash is required")
        @Size(max = 8192, message = "content must be at most 8192 characters")
        String content,
        @Size(max = 8192, message = "secretKey must be at most 8192 characters")
        String secretKey
) {}
