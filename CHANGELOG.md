# Changelog

## [v0.144.0] - 2026-12-06

- Bound `POST /api/v1/utils/crypto/base64` and `POST /api/v1/utils/crypto/base32` `content` at 8192 characters, matching Base58: `@Size(max = 8192)` on `Base64Request.content` / `Base32Request.content` (`400 VALIDATION_ERROR`) plus a pre-allocation guard in `CryptoService.base64` / `CryptoService.base32` (`IllegalArgumentException` → `400 BAD_REQUEST`) so non-HTTP callers cannot bypass bean validation.
- Share one cap constant `CRYPTO_MAX_CONTENT_LENGTH = 8192` across base58/base64/base32 (Base58 guard body byte-identical) and document the shared posture in README.
- Cover the bound end-to-end: `CryptoServiceTest` guard-throws at 8193 + exact 8192 round-trip for both codecs; `CryptoControllerTest` 8193 → `400`/`VALIDATION_ERROR`, 8192 → `200`, no audit-journal entry for rejected requests.

