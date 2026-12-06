# Changelog

## [v0.152.0] - 2026-12-06

- Add `POST /api/v1/utils/crypto/checksum` computing CRC32, CRC32C or Adler32 over UTF-8 content, returning 8-digit uppercase hex plus the unsigned 32-bit decimal value (`ChecksumRequest`/`ChecksumResponse`).
- Journal each call as a replayable `OperationType.CRYPTO_CHECKSUM` entry; unknown algorithms raise `IllegalArgumentException`, blank/oversized/malformed input is a 400 `VALIDATION_ERROR`.
- Document the endpoint, the algorithm table, the known `123456789` vectors and the 8192-character cap in the README crypto guide.

