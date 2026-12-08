package com.example.utiltools.scheduling;

/**
 * The audit seam for scheduler refusals: one call per refused submission.
 *
 * <p>Production wires {@code AuditedOperations} (which implements this interface) so a refusal
 * becomes a journalled {@code MAINTENANCE_SCHEDULER_REJECT} entry. {@link #NO_OP} keeps a scheduler
 * built without an audit journal (and the one-argument scheduler constructor the lifecycle tests
 * use) operational instead of failing to start.</p>
 *
 * <p>Implementations are called on the submitting thread, so they must be thread-safe and should be
 * bounded: {@link MaintenanceSchedulerRejectHandler} swallows anything they throw.</p>
 */
@FunctionalInterface
public interface MaintenanceRejectionRecorder {

    /** Records nothing; the refusal is still visible through {@code rejectionCount()}. */
    MaintenanceRejectionRecorder NO_OP = rejection -> { };

    /** Records one refusal. Must not block indefinitely and must be safe for concurrent calls. */
    void recordRejection(MaintenanceTaskRejection rejection);
}
