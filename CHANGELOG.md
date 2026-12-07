# Changelog

## [v0.169.0] - 2026-12-07

- Add `POST /api/v1/utils/crypto/uuid/v5` deriving an RFC 9562 UUIDv5 from a namespace UUID and raw UTF-8 name via SHA-1.
- Journal the derivation as `CRYPTO_UUID_V5(true)` with byte-identical replay.
- Extend README endpoint table, curl example and route list; cover the RFC 9562 DNS vector, determinism and invalid input in `CryptoServiceTest`/`CryptoControllerTest`.

