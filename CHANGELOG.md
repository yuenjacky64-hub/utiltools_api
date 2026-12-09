# Changelog

## [v0.195.0] - 2026-12-09

- New ReplayState.SUSPENDED: operators can pause a live replay claim without aborting it; resume re-admits under a fresh claim generation.
- New routes: POST /api/v1/utils/audit/entries/{id}/replay/suspend and .../replay/resume with bounded, journaled PENDING->SUCCEEDED/FAILED audit rows.
- ReplayRecord now carries suspensionId/suspendedAt/reason; SUSPENDED claims are invisible to the reaper and reported SKIPPED/SUSPENDED_CLAIM by the verify sweep.

