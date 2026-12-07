# Changelog

## [v0.174.0] - 2026-12-07

- Add `POST /api/v1/utils/crypto/pbkdf2` for bounded PBKDF2-HMAC-SHA256/SHA-512 key derivation (`iterations` 1..1000000, `keyLengthBytes` 16..128, 8192-char `password`/`salt` cap).
- Journal the new route as `CRYPTO_PBKDF2` with the password and the derived key masked in the audit projection, and replay it to `VERIFIED` without a second entry.
- Document the route in the README endpoint table, the crypto guide and the design spec (route/DTO/operation/package listings).

