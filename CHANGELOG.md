# Changelog

## [v0.191.0] - 2026-12-09

- Add CLOSED/OPEN/HALF_OPEN per-client bulkhead quarantine keyed by resolved client key, driven only by wait-lane timeouts, with cooldown re-probing and generation fencing
- Add BulkheadAdmission (ADMITTED/FULL/CLIENT_QUARANTINED), 429 BULKHEAD_CLIENT_QUARANTINED with Retry-After, and quarantine list/fenced reset operator routes
- Add utiltools.bulkhead.quarantine-* properties, bounded transition log, quarantine aggregates in status, and doc updates

