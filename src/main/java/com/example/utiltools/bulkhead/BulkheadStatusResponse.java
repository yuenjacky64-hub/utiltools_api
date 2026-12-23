package com.example.utiltools.bulkhead;

/**
 * Read-only snapshot of the process-wide request bulkhead.
 *
 * <p>Values are as of the call and are not a transactional snapshot: the counters are read without
 * locking the admission path.</p>
 *
 * @param enabled       whether the bulkhead gate is switched on
 * @param maxConcurrent configured instantaneous admission bound
 * @param maxWaitMs     configured bounded wait for a permit
 * @param active        requests currently holding a permit
 * @param available     permits free right now ({@code maxConcurrent - active})
 * @param waiting       admission attempts currently waiting for a permit
 * @param admittedTotal admissions granted since start-up
 * @param rejectedTotal admissions refused since start-up
 * @param waitingClients number of client wait lanes currently queued (a count, never a client key)
 * @param perClientFairness whether per-client round-robin admission is switched on
 * @param quarantinedClients clients currently quarantined ({@code OPEN})
 * @param halfOpenClients  clients currently running a {@code HALF_OPEN} probe
 * @param trackedClients   clients the quarantine registry currently tracks
 * @param operatorResetCount successful fenced operator resets since start-up
 * @param maxConcurrentPerClient configured per-client cap; 0 means no per-client cap
 */
public record BulkheadStatusResponse(boolean enabled, int maxConcurrent, long maxWaitMs, int active,
                                     int available, int waiting, long admittedTotal,
                                     long rejectedTotal, int waitingClients,
                                     boolean perClientFairness, int quarantinedClients,
                                     int halfOpenClients, int trackedClients,
                                     long operatorResetCount, int maxConcurrentPerClient) {
}
