# Changelog

## [v0.173.0] - 2026-12-07

- Add `POST /api/v1/utils/crypto/totp` (GENERATE/VERIFY) implementing RFC 6238 TOTP with SHA1/SHA256/SHA512, 6–8 digits, configurable period and verification window.
- Verify codes in constant time (`MessageDigest.isEqual`) over offsets 0, -1, +1 … up to `windowSteps`; mismatches return `valid=false` instead of throwing.
- Journal TOTP calls as `OperationType.CRYPTO_TOTP` (non-deterministic, non-replayable) with the Base32 `secret` redacted to `***`.
- Split Base32 decoding into a binary-safe `decodeBase32Bytes` helper; `/crypto/base32` contract unchanged.

