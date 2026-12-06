# Changelog

## [v0.157.0] - 2026-12-06

- Add `POST /api/v1/utils/crypto/checksum` computing `CRC32`, `CRC32C` and `ADLER32` over UTF-8 content and returning 8 uppercase hex digits plus the unsigned 32-bit decimal value.
- Journal the new operation as `OperationType.CRYPTO_CHECKSUM(true)` with a deterministic `replayInvoke` branch that replays as `VERIFIED`.
- Document the endpoint in the README endpoint table and the Crypto & Encoding guide (curl examples, algorithm table, response shape, 8192-character cap).
- Cycle 2: merge `origin/main` into `ai-team/UTILTOOLS-157` to clear PR #140 conflicts and close both QA NITs.

