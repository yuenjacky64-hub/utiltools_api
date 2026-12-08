# Changelog

## [v0.190.0] - 2026-12-08

- MaintenanceTaskScheduler now installs MaintenanceSchedulerRejectHandler; every pool refusal journals one payload-free MAINTENANCE_SCHEDULER_REJECT entry (REQ-01)
- Handler bookkeeping is exception-proof and thread-safe (AtomicLong), so the caller-visible refusal stays RejectedExecutionException (REQ-02)
- GET /api/v1/utils/audit/entries gains an optional operation= filter; RejectedExecutionException answers 429 RESOURCE_EXHAUSTED with the caller correlation id
- New suites: MaintenanceTaskSchedulerRejectHandlerTest (4), MaintenanceSchedulerRejectionAuditTest (5), AuditJournalOperationFilterTest (4); GlobalExceptionHandlerTest extended

