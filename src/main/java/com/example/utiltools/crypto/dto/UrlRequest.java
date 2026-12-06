package com.example.utiltools.crypto.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record UrlRequest(
        @NotBlank(message = "action is required: ENCODE or DECODE")
        @Pattern(regexp = "(?i)^(ENCODE|DECODE)$", message = "action must be either ENCODE or DECODE")
        String action,
        @NotBlank(message = "content is required")
        @Size(max = 8192, message = "content must be at most 8192 characters")
        String content,
        @Pattern(regexp = "(?i)^(COMPONENT|PATH|FORM)?$", message = "mode must be one of COMPONENT, PATH or FORM")
        String mode
) {}
