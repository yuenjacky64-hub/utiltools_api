# Changelog

## [v0.165.0] - 2026-12-07

- `POST /api/v1/utils/crypto/hmac/verify` verifies a presented hex HMAC signature over UTF-8 content with `MessageDigest.isEqual` (constant time), returning the normalised JCE `algorithm` and a deterministic `valid` flag.
- New `HmacVerifyRequest` / `HmacVerifyResponse` DTOs reuse the crypto module's algorithm aliases, 8192-character content/secret cap and 128-character signature cap; malformed hex is `400 BAD_REQUEST`, blank or oversized fields `400 VALIDATION_ERROR`.
- Journalled as `CRYPTO_HMAC_VERIFY` through `AuditedOperations` and replayed deterministically by `AuditReplayService`; the journal redacts `secretKey` and the response never echoes `secretKey` or the raw `signature`.
- README documents the route in the endpoint table, the crypto summary row and the new `K. HMAC Signature Verification` section (44 journalled operations).

