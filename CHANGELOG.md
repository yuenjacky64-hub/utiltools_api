# Changelog

## [v0.186.0] - 2026-12-08

- `POST /api/v1/utils/crypto/hash`: `content` and `secretKey` are now capped at 8192 characters in `HashRequest` (`@Size`) and re-checked in `CryptoService.hash` before any `MessageDigest`/`Mac` work, returning `400 VALIDATION_ERROR` (`@Size`) or `400 BAD_REQUEST` (direct service callers) instead of hashing unbounded input.
- Tests: `CryptoServiceTest#shouldEnforceHashContentAndSecretKeyCaps`, `CryptoControllerTest#shouldBoundHashContent` / `#shouldBoundHashSecretKey` / `#shouldNotJournalOverCapHashRequests` (8192 accepted, 8193 rejected, no `CRYPTO_HASH` journal entry on rejection).
- Docs: README hash/HMAC sections, endpoint row, and the batch-hash (`/jobs/hash`) validation table now state the shared 8192-character cap and its per-item execution-time failure mode.

