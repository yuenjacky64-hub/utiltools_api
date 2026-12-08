# Changelog

## [v0.190.2] - 2026-12-08

### Added
- `MaintenanceSchedulerPoolInvariantTest` and `MaintenancePassGuardRefusalOrderTest` covering scheduler pool exhaustion, `MAINTENANCE_SCHEDULER_REJECT` journaling with the 429 `RESOURCE_EXHAUSTED` refusal echoing the same `requestId`, and every per-pass guard refusal path (gate precedence, `reason` validation order, exactly-once attempt-slot release, dead-slot reclamation by the next tick).
### Changed
- JavaDoc concurrency invariants `INV-POOL-1..4` (`MaintenanceTaskScheduler`, `MaintenanceSchedulerRejectHandler#rejectedExecution`) and `INV-GATE-1..5` (`MaintenancePassGuard` `suspend`/`resume`/`reset`/`detachAbandoned`) now state the pool thread budget, the never-throwing rejection handler contract, gate mutual exclusion and precedence, exactly-once slot release and dead-slot recovery. No production statement changed — JavaDoc and tests only.

