package com.example.utiltools.crypto.dto;

/**
 * RFC 6238 TOTP generation or verification result.
 *
 * <p>{@code algorithm} is the JCE name actually used ({@code HmacSHA1}, {@code HmacSHA256},
 * {@code HmacSHA512}); {@code timestampEpochSeconds} and {@code counter} are the effective values, so a caller
 * that omitted the timestamp still knows which time step was evaluated. {@code code} is non-null only for
 * {@code GENERATE}; {@code matchedOffsetStep} and {@code matchedCounter} are non-null only for a matching
 * {@code VERIFY}, with {@code matchedCounter == counter + matchedOffsetStep}. Neither the {@code secret} nor
 * the decoded key is ever part of a response.
 */
public record TotpResponse(
        String action,
        String algorithm,
        int digits,
        int periodSeconds,
        long timestampEpochSeconds,
        long counter,
        String code,
        boolean valid,
        Integer matchedOffsetStep,
        Long matchedCounter
) {}
