# Changelog

## [v0.185.0] - 2026-12-08

- `POST /api/v1/utils/jobs/{jobId}/redrive` buys exactly one more attempt for an exhausted `FAILED` batch-hash job, fenced by `expectedAttempt`, atomic with quota/capacity admission: a refused redrive restores the exact pre-call snapshot, consumes neither an attempt nor a redrive and leaks no slot.
- `GET /api/v1/utils/jobs/redrives` exposes a bounded payload-free redrive history, newest first, `limit` clamped 1..100; `redrives`/`maxRedrives` and the quarantine `maxRedrives`/`redriveExhaustedCount` are additive projections that keep every existing constructor shape and JSON name.
- New `utiltools.jobs.max-redrives` (default 3, `0` disables, negative fails startup). `retry`, `retry-failed` and auto-failover semantics are unchanged, so redrive is the sole exit from an exhausted-attempt `FAILED` job.

