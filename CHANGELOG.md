# Changelog

## [v0.170.0] - 2026-12-07

- `POST /api/v1/utils/crypto/totp`: RFC 6238 TOTP generation and constant-time windowed verification (SHA1/SHA256/SHA512, 6-8 digits, 1-300s period, windowSteps 0-10), journaled as non-deterministic `CRYPTO_TOTP` with `secret` redacted to `***`.

