# Changelog

## [v0.192.0] - 2026-12-09

- Add read-only `GET /api/v1/utils/crypto/random` returning `length` (1..1024, default 16) cryptographically secure random bytes from a single `java.security.SecureRandom`, encoded as uppercase two-digit `HEX` (default), standard padded `BASE64` or URL-safe unpadded `BASE64URL` (`encoding` is case-insensitive, blank defaults to `HEX`).
- Add `RandomResponse(encoding, length, value)`; `length` is the pre-encoding byte count.
- Out-of-range lengths and unknown encodings raise static-message `IllegalArgumentException` -> `400 BAD_REQUEST`; refusals happen before `byte[]` allocation and never echo caller input.
- Route is service-direct: no `AuditedOperations`, no `OperationType` constant, so generated secrets never enter the audit journal.
- Docs: README `## API Endpoints Reference` row, design-spec `crypto/dto` tree entry and §4.3 route row; both derived-doc gates green.
- Tests: 10 new `CryptoServiceTest` + 12 new `CryptoControllerTest` cases (defaults, each encoding, bounds 1/1024/0/1025, BASE32, non-numeric length, normalisation, non-repeat, no journal); full suite 1496 green.

