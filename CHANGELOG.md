# Changelog

## [v0.183.0] - 2026-12-08

- Add `POST /api/v1/utils/crypto/pbkdf2`: bounded, deterministic PBKDF2-HMAC-SHA256/SHA-512 key derivation (password/salt <= 8192 chars, iterations 1..1000000, keyLengthBytes 16..128).
- Journal as `CRYPTO_PBKDF2` with the derived key and password masked in audit reads; successful entries replay as `VERIFIED` without a second entry.
- Tests: RFC SHA-256/SHA-512 vectors, Unicode inputs, determinism, bounds rejection before `SecretKeyFactory`, HTTP 400 `VALIDATION_ERROR` matrix, journal/replay assertions.
- Docs: README endpoint table + crypto guide §M, design-spec route/DTO/operation/package listings, test counts resynced to 1382 counted `@Test` methods.

