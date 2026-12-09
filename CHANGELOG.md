# Changelog

## [v0.193.0] - 2026-12-09

- Add `POST /api/v1/utils/crypto/base85` (REQ-01/REQ-03): `Base85Request`/`Base85Response` DTOs with `ENCODE|DECODE` pattern validation and an 8192-character content cap, mapped on `CryptoController` behind the standard `ApiResponse.success` envelope.
- Add a deterministic RFC 1924 codec to `CryptoService` (REQ-02): 4-byte big-endian groups over the 85-character alphabet `0-9A-Za-z!#$%&()*+-;<=>?@^_`{|}~`, zero-padded final partial group emitting `ceil(5n/4)` characters; decode pads with the brief's `'u'` digit, rounds to the nearest multiple of `256^r`, and rejects off-alphabet characters and non-UTF-8 results.
- Journal and replay (REQ-04): `OperationType.CRYPTO_BASE85(true)`, `AuditedOperations.base85(...)` and a `CRYPTO_BASE85` `replayInvoke` branch so journalled replay re-encodes deterministically.
- Tests (REQ-05): known-vector, empty/partial-group, Unicode round-trip, invalid-alphabet, non-UTF-8, 8192-cap and MockMvc 200/400 coverage plus a 16,510-vector exhaustive partial-group pin; suite 1508 tests, 0 failures.
- Docs (REQ-06): README crypto capability line, endpoint row and codec notes, plus design-spec route/DTO/operation rows; counts re-synced (108 routes, 61 operations, 1505 `@Test` methods).

