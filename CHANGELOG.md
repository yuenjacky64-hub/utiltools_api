# Changelog

## [v0.153.0] - 2026-12-06

- Per-client admission quota (`utiltools.contact.max-active-submissions-per-client`, default 20) over non-terminal (QUEUED/DISPATCHING) contact submissions; over-quota callers get `429 CONTACT_QUOTA_EXCEEDED` with bounded `limit`/`activeSubmissions` details (startup fails on a non-positive value).
- Round-barrier round-robin dispatcher with per-client FIFO lanes replaces the single global FIFO hand-off, so one caller can no longer head-of-line-block every other client; exactly-once release on terminal transitions, retention eviction and rejected admission.
- `GET /api/v1/utils/contact/submissions/quarantine-status` now reports `maxActiveSubmissionsPerClient`; README and `application.properties` document the new knob and error code.

