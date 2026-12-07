# Changelog

## [v0.162.0] - 2026-12-07

- `IdnRequest` validates `action` (`ENCODE`/`DECODE`, case-insensitive) and `domain` (max 1024); illegal or oversized labels surface as `400 BAD_REQUEST`, unknown actions as `400 VALIDATION_ERROR`.

