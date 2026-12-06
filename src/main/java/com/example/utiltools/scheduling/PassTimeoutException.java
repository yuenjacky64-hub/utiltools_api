package com.example.utiltools.scheduling;

/**
 * Raised when one tick of a maintenance pass has not completed inside
 * {@code utiltools.scheduling.pass-timeout-ms} (REQ-02).
 *
 * <p>The exception is thrown <em>inside</em> the pass's {@code resilience.CircuitBreaker} delegate,
 * on the scheduler lane that holds the breaker admission, so the pass is quarantined by the existing
 * failure threshold / cooldown / probe-lease machinery exactly as any other failing tick. It is
 * rethrown to the scheduler as a {@link RuntimeException} so the tick is still logged.</p>
 *
 * <p>The message carries only the {@link MaintenancePass} name and the configured deadline: pass
 * names are enum constants, so no operator data reaches the audit trail through it.</p>
 */
public final class PassTimeoutException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public PassTimeoutException(MaintenancePass pass, long timeoutMs) {
        super("maintenance pass " + pass.name()
                + " exceeded utiltools.scheduling.pass-timeout-ms=" + timeoutMs);
    }
}
