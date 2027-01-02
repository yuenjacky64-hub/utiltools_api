package com.example.utiltools.common;

import com.example.utiltools.bulkhead.BulkheadDrainConflictException;
import com.example.utiltools.bulkhead.BulkheadQuarantineConflictException;
import com.example.utiltools.bulkhead.BulkheadQuarantineNotFoundException;
import com.example.utiltools.contact.ContactDeliveryQuarantineConflictException;
import com.example.utiltools.contact.ContactDeliveryQuarantineNotFoundException;
import com.example.utiltools.contact.ContactDeliveryQuarantinedException;
import com.example.utiltools.contact.ContactDispatchGateConflictException;
import com.example.utiltools.contact.ContactDispatchSuspendedException;
import com.example.utiltools.contact.ContactIdempotencyConflictException;
import com.example.utiltools.contact.ContactPendingLimitExceededException;
import com.example.utiltools.contact.ContactQueueFullException;
import com.example.utiltools.contact.ContactQuotaExceededException;
import com.example.utiltools.contact.ContactSubmissionNotFoundException;
import com.example.utiltools.contact.ContactTransitionConflictException;
import com.example.utiltools.json.exception.JsonPatchRollbackException;
import com.example.utiltools.jobs.IdempotencyConflictException;
import com.example.utiltools.jobs.JobAdmissionGateConflictException;
import com.example.utiltools.jobs.JobAdmissionSuspendedException;
import com.example.utiltools.jobs.JobCancellationConflictException;
import com.example.utiltools.jobs.JobNotFoundException;
import com.example.utiltools.jobs.JobPauseConflictException;
import com.example.utiltools.jobs.JobQueueFullException;
import com.example.utiltools.jobs.JobQuotaExceededException;
import com.example.utiltools.jobs.JobRestartConflictException;
import com.example.utiltools.jobs.JobRetryConflictException;
import com.example.utiltools.resilience.CircuitBreakerOpenException;
import com.example.utiltools.resilience.FingerprintResetConflictException;
import com.example.utiltools.resilience.PassResetConflictException;
import com.example.utiltools.scheduling.PassSuspensionConflictException;
import com.example.utiltools.text.exception.RegexTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidationException(MethodArgumentNotValidException ex) {
        List<String> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .toList();
        ApiResponse<Void> response = ApiResponse.error("Validation failed", "VALIDATION_ERROR", errors);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalArgumentException(IllegalArgumentException ex) {
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "BAD_REQUEST", null);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    /**
     * Method-level ({@code @Validated}) constraint failures, e.g. a malformed contact dispatch
     * {@code suspensionId} path variable. Bounded details only: the constraint message, never the
     * offending caller value, so the 400 body cannot echo caller-controlled text back.
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(ConstraintViolationException ex) {
        List<String> errors = ex.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage).sorted().toList();
        ApiResponse<Void> response = ApiResponse.error("Validation failed", "VALIDATION_ERROR", errors);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(RegexTimeoutException.class)
    public ResponseEntity<ApiResponse<Void>> handleRegexTimeout(RegexTimeoutException ex) {
        // Only the configured timeout is surfaced, never caller text: the 422 body stays bounded.
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "REGEX_TIMEOUT",
                Map.of("timeoutMs", ex.timeoutMs()));
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(response);
    }

    @ExceptionHandler(JsonPatchRollbackException.class)
    public ResponseEntity<ApiResponse<Void>> handleJsonPatchRollback(JsonPatchRollbackException ex) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("failedOperationIndex", ex.failedIndex());
        details.put("failedOperation", ex.failedOperation());
        details.put("failedPath", ex.failedPath());
        details.put("operationsRolledBack", ex.operationsRolledBack());
        details.put("reason", ex.reason());
        details.put("audit", ex.audit());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "PATCH_ROLLBACK", details);
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(response);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleHttpMessageNotReadable(HttpMessageNotReadableException ex) {
        ApiResponse<Void> response = ApiResponse.error("Malformed JSON request body: " + ex.getMessage(), "BAD_REQUEST", null);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgumentTypeMismatch(MethodArgumentTypeMismatchException ex) {
        ApiResponse<Void> response = ApiResponse.error(
                "Invalid value '" + ex.getValue() + "' for parameter '" + ex.getName() + "'", "BAD_REQUEST", null);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(AuditEntryNotFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleAuditEntryNotFoundException(AuditEntryNotFoundException ex) {
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "NOT_FOUND", null);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(response);
    }

    @ExceptionHandler(ReplayConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleReplayConflictException(ReplayConflictException ex) {
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "REPLAY_CONFLICT", null);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(ReapConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleReapConflictException(ReapConflictException ex) {
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "REAP_CONFLICT", null);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(JobQueueFullException.class)
    public ResponseEntity<ApiResponse<Void>> handleJobQueueFull(JobQueueFullException ex) {
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "QUEUE_FULL", null);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(response);
    }

    @ExceptionHandler(JobNotFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleJobNotFound(JobNotFoundException ex) {
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "JOB_NOT_FOUND", null);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(response);
    }

    @ExceptionHandler(JobQuotaExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleJobQuotaExceeded(JobQuotaExceededException ex) {
        // Bounded integers only: no client key and no job id, so a 429 cannot reveal another
        // client's activity.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("limit", ex.limit());
        details.put("activeJobs", ex.activeJobs());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "JOB_QUOTA_EXCEEDED", details);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(response);
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleIdempotencyConflict(IdempotencyConflictException ex) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("idempotencyKey", ex.idempotencyKey());
        details.put("existingJobId", ex.existingJobId());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "IDEMPOTENCY_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(JobCancellationConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleJobCancellationConflict(JobCancellationConflictException ex) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("jobId", ex.jobId());
        details.put("status", ex.status() != null ? ex.status().name() : null);
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "JOB_CANCELLATION_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(CircuitBreakerOpenException.class)
    public ResponseEntity<ApiResponse<Void>> handleCircuitBreakerOpen(CircuitBreakerOpenException ex) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("state", ex.state() != null ? ex.state().name() : null);
        details.put("resetAt", ex.resetAt());
        details.put("reason", ex.reason());
        ApiResponse<Void> response = ApiResponse.error("Service unavailable: circuit breaker is open", "CIRCUIT_OPEN", details);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(response);
    }

    @ExceptionHandler(JobRetryConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleJobRetryConflict(JobRetryConflictException ex) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("jobId", ex.jobId());
        details.put("status", ex.status() != null ? ex.status().name() : null);
        details.put("attempt", ex.attempt());
        details.put("maxAttempts", ex.maxAttempts());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "JOB_RETRY_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(JobRestartConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleJobRestartConflict(JobRestartConflictException ex) {
        // Bounded scalars only: jobId, the observed status, the two attempt counters and the two
        // restart budget counters. Neither the operator reason nor any payload is surfaced.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("jobId", ex.jobId());
        details.put("status", ex.status() != null ? ex.status().name() : null);
        details.put("attempt", ex.attempt());
        details.put("maxAttempts", ex.maxAttempts());
        details.put("restarts", ex.restarts());
        details.put("maxRestarts", ex.maxRestarts());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "JOB_RESTART_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(JobPauseConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleJobPauseConflict(JobPauseConflictException ex) {
        // Bounded scalars only: jobId, the observed status and the observed attempt. No clientKey,
        // secretKey, fingerprint, item payload or operator reason is surfaced by a refused pause or
        // resume (REQ-02).
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("jobId", ex.jobId());
        details.put("status", ex.status() != null ? ex.status().name() : null);
        details.put("attempt", ex.attempt());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "JOB_PAUSE_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(JobAdmissionSuspendedException.class)
    public ResponseEntity<ApiResponse<Void>> handleJobAdmissionSuspended(
            JobAdmissionSuspendedException ex) {
        // Bounded detail only: the instant the active suspension was opened. Neither the operator
        // reason nor the release token is surfaced by a refused admission.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("suspendedAt", ex.suspendedAt());
        ApiResponse<Void> response =
                ApiResponse.error(ex.getMessage(), "JOB_ADMISSION_SUSPENDED", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(JobAdmissionGateConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleJobAdmissionGateConflict(
            JobAdmissionGateConflictException ex) {
        // Bounded details only: the refusal kind and the still-active gate instant, never request text.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", ex.kind().name());
        details.put("suspendedAt", ex.suspendedAt());
        ApiResponse<Void> response =
                ApiResponse.error(ex.getMessage(), "JOB_ADMISSION_GATE_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(PassResetConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handlePassResetConflict(PassResetConflictException ex) {
        // Bounded pass/state/count only: the exception already clamps and never carries attempt text.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("pass", ex.pass());
        details.put("actualState", ex.actualState() != null ? ex.actualState().name() : null);
        details.put("actualConsecutiveFailures", ex.actualConsecutiveFailures());
        details.put("expectedConsecutiveFailures", ex.expectedConsecutiveFailures());
        details.put("reason", ex.reason() != null ? ex.reason().name() : null);
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "PASS_RESET_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(FingerprintResetConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleFingerprintResetConflict(
            FingerprintResetConflictException ex) {
        // Bounded fingerprint/state/count only: the exception already clamps and never carries
        // request text, so the 409 body stays byte-identical across refusal cycles.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("pass", ex.fingerprint());
        details.put("actualState", ex.actualState() != null ? ex.actualState().name() : null);
        details.put("actualConsecutiveFailures", ex.actualConsecutiveFailures());
        details.put("expectedState", ex.expectedState() != null ? ex.expectedState().name() : null);
        details.put("expectedConsecutiveFailures", ex.expectedConsecutiveFailures());
        details.put("reason", ex.reason() != null ? ex.reason().name() : null);
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "PASS_RESET_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(PassSuspensionConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handlePassSuspensionConflict(
            PassSuspensionConflictException ex) {
        // Bounded details only: the refusal kind and the still-active gate instant, never request text.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", ex.kind().name());
        details.put("suspendedAt", ex.suspendedAt());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "PASS_SUSPENSION_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(ContactTransitionConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleContactTransitionConflict(
            ContactTransitionConflictException ex) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("submissionId", ex.submissionId());
        details.put("status", ex.status() != null ? ex.status().name() : null);
        details.put("attempt", ex.attempt());
        details.put("maxAttempts", ex.maxAttempts());
        details.put("reason", ex.reason());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "CONTACT_TRANSITION_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(ContactIdempotencyConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleContactIdempotencyConflict(
            ContactIdempotencyConflictException ex) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("idempotencyKey", ex.idempotencyKey());
        details.put("existingSubmissionId", ex.existingSubmissionId());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "CONTACT_IDEMPOTENCY_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(ContactQueueFullException.class)
    public ResponseEntity<ApiResponse<Void>> handleContactQueueFull(ContactQueueFullException ex) {
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "CONTACT_QUEUE_FULL", null);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(response);
    }

    @ExceptionHandler(ContactQuotaExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleContactQuotaExceeded(ContactQuotaExceededException ex) {
        // Bounded integers only: no client key and no submission id, so a 429 cannot reveal
        // another client's activity.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("limit", ex.limit());
        details.put("activeSubmissions", ex.activeSubmissions());
        ApiResponse<Void> response =
                ApiResponse.error(ex.getMessage(), "CONTACT_QUOTA_EXCEEDED", details);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(response);
    }

    @ExceptionHandler(ContactDeliveryQuarantinedException.class)
    public ResponseEntity<ApiResponse<Void>> handleContactDeliveryQuarantined(
            ContactDeliveryQuarantinedException ex) {
        // Bounded details only: the opaque quarantine id, the whole-second Retry-After value and the
        // effective threshold. Never the client key, a submission id or any row payload.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("quarantineId", ex.quarantineId());
        details.put("retryAfterSeconds", ex.retryAfterSeconds());
        details.put("threshold", ex.threshold());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(),
                ContactDeliveryQuarantinedException.ERROR_CODE, details);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, Integer.toString(ex.retryAfterSeconds()))
                .body(response);
    }

    @ExceptionHandler(ContactDeliveryQuarantineConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleContactDeliveryQuarantineConflict(
            ContactDeliveryQuarantineConflictException ex) {
        // Bounded details only: the refusal kind and the operator-supplied opaque quarantine id.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", ex.kind().name());
        details.put("quarantineId", ex.quarantineId());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(),
                ContactDeliveryQuarantineConflictException.ERROR_CODE, details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(ContactDeliveryQuarantineNotFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleContactDeliveryQuarantineNotFound(
            ContactDeliveryQuarantineNotFoundException ex) {
        // One indistinguishable 404 for an unknown id, an evicted entry and a disabled feature.
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(),
                ContactDeliveryQuarantineNotFoundException.ERROR_CODE, null);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(response);
    }

    @ExceptionHandler(ContactPendingLimitExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleContactPendingLimitExceeded(
            ContactPendingLimitExceededException ex) {
        // Bounded integers only: the effective per-client pending ceiling and the client's own
        // current pending count, never the client key, a submission id or any row payload.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("limit", ex.limit());
        details.put("pending", ex.pending());
        ApiResponse<Void> response =
                ApiResponse.error(ex.getMessage(), "CONTACT_PENDING_LIMIT_EXCEEDED", details);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(response);
    }

    @ExceptionHandler(ContactSubmissionNotFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleContactSubmissionNotFound(
            ContactSubmissionNotFoundException ex) {
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(), "CONTACT_SUBMISSION_NOT_FOUND", null);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(response);
    }

    @ExceptionHandler(ContactDispatchSuspendedException.class)
    public ResponseEntity<ApiResponse<Void>> handleContactDispatchSuspended(
            ContactDispatchSuspendedException ex) {
        // Bounded detail only: the instant the active suspension was opened. Neither the operator
        // reason nor the release token is surfaced by a refused admission.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("suspendedAt", ex.suspendedAt());
        ApiResponse<Void> response =
                ApiResponse.error(ex.getMessage(), "CONTACT_DISPATCH_SUSPENDED", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(ContactDispatchGateConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleContactDispatchGateConflict(
            ContactDispatchGateConflictException ex) {
        // Bounded details only: the refusal kind and the still-active gate instant, never request text.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", ex.kind().name());
        details.put("suspendedAt", ex.suspendedAt());
        ApiResponse<Void> response =
                ApiResponse.error(ex.getMessage(), "CONTACT_DISPATCH_GATE_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(BulkheadQuarantineNotFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleBulkheadQuarantineNotFound(
            BulkheadQuarantineNotFoundException ex) {
        // The id is echoed because the operator supplied it; nothing about the caller is exposed.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("quarantineId", ex.quarantineId());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(),
                "BULKHEAD_QUARANTINE_NOT_FOUND", details);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(response);
    }

    @ExceptionHandler(BulkheadQuarantineConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleBulkheadQuarantineConflict(
            BulkheadQuarantineConflictException ex) {
        // Bounded scalars only: the fence reason, the live state and the live counter, never a key.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("quarantineId", ex.quarantineId());
        details.put("reason", ex.reason() != null ? ex.reason().name() : null);
        details.put("state", ex.actualState() != null ? ex.actualState().name() : null);
        details.put("consecutiveFailures", ex.actualConsecutiveFailures());
        details.put("expectedConsecutiveFailures", ex.expectedConsecutiveFailures());
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(),
                "BULKHEAD_QUARANTINE_CONFLICT", details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(BulkheadDrainConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleBulkheadDrainConflict(
            BulkheadDrainConflictException ex) {
        // Bounded scalars only: the refusal kind and the close instant of the still-active gate.
        // The live drainId is deliberately never echoed, so a refused suspend cannot leak a token.
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", ex.kind() != null ? ex.kind().name() : null);
        details.put("drainedAt", ex.drainedAt() != null ? ex.drainedAt().toString() : null);
        ApiResponse<Void> response = ApiResponse.error(ex.getMessage(),
                BulkheadDrainConflictException.ERROR_CODE, details);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleGeneralException(Exception ex) {
        ApiResponse<Void> response = ApiResponse.error("An unexpected error occurred: " + ex.getMessage(), "INTERNAL_SERVER_ERROR", null);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
    }

    /**
     * UTILTOOLS-198: a refused maintenance submission is a capacity answer, not a server fault.
     *
     * <p>One arm covers both shapes: a direct {@code ScheduledThreadPoolExecutor} submission throws
     * the JDK {@link RejectedExecutionException}, and Spring's {@code TaskRejectedException} (what
     * {@code ThreadPoolTaskScheduler.execute} throws) is a subclass of it. The body is a fixed
     * string — the executor's own message carries pool internals — and the journalled
     * {@code MAINTENANCE_SCHEDULER_REJECT} entry named by the echoed {@code requestId} is where the
     * detail lives.</p>
     */
    @ExceptionHandler(RejectedExecutionException.class)
    public ResponseEntity<ApiResponse<Void>> handleRejectedExecution(RejectedExecutionException ex) {
        ApiResponse<Void> response = ApiResponse.error(
                "Maintenance scheduler rejected the submission",
                "RESOURCE_EXHAUSTED", null);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(response);
    }
}
