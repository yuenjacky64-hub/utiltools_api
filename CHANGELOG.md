# Changelog

## [v0.148.0] - 2026-12-06

- Add `utiltools.scheduling.pass-timeout-ms` (default `30000`, validated `1..3600000`): a hung `@Scheduled` maintenance pass is interrupted at a per-tick deadline.
- `MaintenancePassGuard.run` rethrows a timed-out body as `PassTimeoutException` inside the existing circuit, recording a `TIMED_OUT` failure and freeing the scheduler lane.
- Abandoned interrupt-ignoring bodies are marked overrunning, refuse further attempts for that pass, and are capped at 8 attempts on daemon threads.
- `GET /api/v1/utils/maintenance/passes` reports `timeoutMs`, `timeouts`, `lastTimeoutAt`, `overrunning`, `overruns`; README documents the property and fields.

