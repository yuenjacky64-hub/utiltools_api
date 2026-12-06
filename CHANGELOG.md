# Changelog

## [v0.146.0] - 2026-12-06

- Add `POST /api/v1/utils/crypto/hex` to encode UTF-8 text to uppercase RFC 4648 hex or decode strict hex back to UTF-8 (case-insensitive, 8192-character cap, 400 BAD_REQUEST on odd-length/non-hex/invalid-UTF-8 input).
- Register `CRYPTO_HEX` as a deterministic operation type journalled PENDING to SUCCEEDED/FAILED and replayable through `CryptoService.hex`.
- Extend `CryptoServiceTest`/`CryptoControllerTest` with hex coverage and add the README endpoint row (test count 1030 to 1049).

