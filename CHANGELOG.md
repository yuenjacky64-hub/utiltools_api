# Changelog

## [v0.180.0] - 2026-12-08

- CircuitBreaker.evictIfFull now only evicts CLOSED machines; a full map with every machine OPEN/HALF_OPEN refuses the new fingerprint with CircuitBreakerOpenException instead of discarding quarantine state
- New CircuitTrigger.CAPACITY_EXHAUSTED books exactly one bounded audit row per refusal (fingerprint + bound only)
- Read-only lookups (state, counters, resetAt, probeInFlight, probeLeaseExpiresAt, fingerprintStates) no longer reorder the access-ordered machine map
- GET /api/v1/utils/resilience exposes maxFingerprints, evictedClosed and rejectedAdmissions; new validated utiltools.resilience.max-fingerprints property (default 256, minimum 1)

