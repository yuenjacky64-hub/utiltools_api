# Changelog

## [v0.171.0] - 2026-12-07

- Add POST /api/v1/utils/maintenance/passes/{pass}/detach: an operator-fenced, compare-and-clear recovery that detaches the named abandoned maintenance attempt exactly once, freeing its attempt slot so a fresh body is admitted and a quarantined pass can be reset.
- Give every maintenance Attempt a bounded, stable attemptId (passName-sequence) and expose it as abandonedAttemptId only while that attempt is the pass's abandoned one.
- Add per-pass detaches / lastDetachAt telemetry to GET /api/v1/utils/maintenance/passes; the read-only projection still mutates nothing.
- Make attempt-slot release idempotent per physical attempt, so a detached thread's late exit cannot double-decrement liveAttemptThreads or clear a newer attempt's abandoned flag.
- Fenced semantics: 400 VALIDATION_ERROR (malformed body), 400 BAD_REQUEST (unknown pass), 409 PASS_RESET_CONFLICT (NO_ABANDONED_ATTEMPT or ATTEMPT_ID_MISMATCH) with no state change; detach is not a circuit transition and writes no audit row.

