# Changelog

## [v0.154.0] - 2026-12-06

- `CircuitTrigger.OPERATOR_RESET` and single-winner `CircuitBreaker.reset(fingerprint, expectedState, expectedConsecutiveFailures)` clear one `OPEN` pass only when the live state and failure count still match (REQ-01, REQ-02, REQ-07).
- `MaintenancePassGuard.reset(...)` refuses while a timed-out attempt is still alive and records additive `resets` / `lastResetAt` in the pass snapshot and `GET /passes` rows (REQ-03, REQ-06).
- New audited `POST /api/v1/utils/maintenance/passes/{pass}/reset`: 200 with the updated row, 400 `VALIDATION_ERROR`/`BAD_REQUEST`, 409 `PASS_RESET_CONFLICT` with bounded details (REQ-04, REQ-05); both existing GET routes stay read-only.

