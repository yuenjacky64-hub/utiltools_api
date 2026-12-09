# Changelog

## [v0.194.0] - 2026-12-09

- Per-fingerprint circuit breaker reset now returns its own 409 vocabulary: `details.reason` is `STATE_MISMATCH`, `COUNT_MISMATCH`, `LIVE_PROBE` or `UNKNOWN_PASS` on `POST /api/v1/utils/resilience/reset` (maintenance-pass reset keeps `NOT_OPEN` / `FAILURE_COUNT_MISMATCH` / `PROBE_LEASE_LIVE` via a lossless adapter).
- New `FingerprintResetConflictException` + `GlobalExceptionHandler` mapping; all four reset fences stay pre-mutation, so a refusal leaves state, counters, deadlines and audit trail byte-identical.
- Capacity pressure is pinned as a read-only refusal: with every machine quarantined, `rejectedAdmissions()` +1, `evictedClosed()` unchanged, `fingerprintStates()` size = `MAX_FINGERPRINTS`, and only `CLOSED` machines are ever evicted.
- `QUARANTINE` / `CAPACITY_EXHAUSTED` rows always carry the normalised fingerprint key, never the raw `X-Client-Fingerprint` value.

