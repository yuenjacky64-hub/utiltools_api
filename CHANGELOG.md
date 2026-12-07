# Changelog

## [v0.168.0] - 2026-12-07

- POST /api/v1/utils/contact/submissions/{id}/heartbeat renews a live DISPATCHING attempt's execution lease under registryLock, fenced by attempt generation and a strictly-live lease; refusals never mutate the submission and journal exactly one bounded non-replayable CONTACT_HEARTBEAT row

