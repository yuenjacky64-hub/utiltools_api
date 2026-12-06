# Changelog

## [v0.149.0] - 2026-12-06

- Add `ReplayState.ABORTED` and a non-secret per-claim `claimId` generation fence to `ReplayRecord` (REQ-01, REQ-02).
- Add `AuditJournalService.abortReplay(id, claimId, reason)` and `AuditReplayService.abort(...)`, serialized under the journal lock so exactly one transition wins (REQ-03, REQ-06).
- Add `POST /api/v1/utils/audit/entries/{id}/replay/abort` and `GET /api/v1/utils/audit/replay-aborts`, backed by a payload-free `ReplayAbortRecord` log capped at `utiltools.audit.max-entries` (REQ-04, REQ-05).
- Document the abort lifecycle, endpoint rows and 1093-test summary in README; deterministic latch/clock tests in the four audit test classes (REQ-07, REQ-08).

