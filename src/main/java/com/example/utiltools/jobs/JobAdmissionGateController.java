package com.example.utiltools.jobs;

import com.example.utiltools.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator routes for the process-wide batch-hash job admission suspension gate (REQ-01):
 * {@code GET} reads the live gate snapshot, {@code POST /suspend} closes the gate and
 * {@code POST /resume} reopens it with the exact active {@code suspensionId}.
 *
 * <p>The gate only fences <em>new</em> admissions — a submit, a retry, a retry-failed, a redrive
 * and the reaper's automatic lease-expiry failover are refused with
 * {@code 409 JOB_ADMISSION_SUSPENDED} (REQ-02) — while already-admitted {@code QUEUED} /
 * {@code RUNNING} jobs keep dispatching, hashing, heartbeating, cancelling, completing and being
 * reaped or evicted (REQ-03, drain-not-drop). Neither route rewrites a job row and neither route
 * writes an audit journal entry (INV-AG-3).</p>
 *
 * <p>The suspend and resume bodies are validated before the gate is touched: a missing, blank,
 * oversized or control-character reason or token answers {@code 400 VALIDATION_ERROR}, a duplicate
 * suspend or a resume with a missing, stale or wrong token answers {@code 409
 * JOB_ADMISSION_GATE_CONFLICT}, and no refusal mutates the gate snapshot.</p>
 *
 * <p>The literal {@code /admission-gate} segment is a distinct mapping on its own controller, so it
 * is matched before {@code GET /api/v1/utils/jobs/{jobId}} on {@link BatchJobController}.</p>
 */
@Tag(name = "Batch Hash Job Admission Gate",
        description = "Process-wide, token-fenced suspension gate for new batch-hash job admissions; "
                + "already-admitted jobs keep draining while the gate is closed")
@Validated
@RestController
@RequestMapping("/api/v1/utils/jobs/admission-gate")
public class JobAdmissionGateController {

    private final BatchHashJobService service;

    public JobAdmissionGateController(BatchHashJobService service) {
        this.service = service;
    }

    @Operation(summary = "Read the process-wide job admission suspension gate",
            description = "Returns the live gate snapshot: suspended=false with null components "
                    + "while the gate is released, or suspended=true with the active "
                    + "suspensionId, suspendedAt and reason while it is closed. The read mutates "
                    + "nothing, gates nothing and writes no audit journal entry.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "JOB_ADMISSION_GATE_SNAPSHOT: suspended, suspensionId, "
                        + "suspendedAt and reason")
    })
    @GetMapping
    public ResponseEntity<ApiResponse<JobAdmissionGateResponse>> admissionGate() {
        return ResponseEntity.ok(ApiResponse.success(service.admissionGate()));
    }

    @Operation(summary = "Suspend new batch-hash job admissions process-wide",
            description = "Closes the admission gate under the job registry lock: every new submit, "
                    + "retry, retry-failed, redrive and scheduled automatic lease-expiry failover "
                    + "answers 409 JOB_ADMISSION_SUSPENDED until the gate is resumed with the "
                    + "returned suspensionId. Already-admitted QUEUED/RUNNING jobs keep "
                    + "dispatching, hashing, heartbeating, cancelling, completing and being reaped "
                    + "or evicted, and no job row is rewritten by the suspend itself. A second "
                    + "suspend while the gate is closed is a 409 JOB_ADMISSION_GATE_CONFLICT that "
                    + "leaves the gate unchanged.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "JOB_ADMISSION_GATE_SNAPSHOT of the newly closed gate, including "
                        + "the release token"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR: the reason is missing, blank, longer than 200 "
                        + "characters or carries control characters"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "JOB_ADMISSION_GATE_CONFLICT: the gate is already suspended")
    })
    @PostMapping("/suspend")
    public ResponseEntity<ApiResponse<JobAdmissionGateResponse>> suspendAdmissionGate(
            @Valid @RequestBody JobAdmissionSuspendRequest request) {
        return ResponseEntity.ok(ApiResponse.success(
                service.suspendAdmission(request.reason()), "job admission suspended"));
    }

    @Operation(summary = "Resume new batch-hash job admissions with the active token",
            description = "Reopens the admission gate only when the body carries the exact active "
                    + "suspensionId; the released interval is echoed once with suspended=false and "
                    + "the token is then dropped. A stale or foreign token answers 409 "
                    + "JOB_ADMISSION_GATE_CONFLICT with details.kind TOKEN_MISMATCH and a resume "
                    + "while no gate is active answers NOT_SUSPENDED, both without mutation. No "
                    + "job row is rewritten, no reaper decision is undone and no audit journal "
                    + "entry is written.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "JOB_ADMISSION_GATE_SNAPSHOT of the released gate "
                        + "(suspended=false, no token retained)"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR: the suspensionId is missing, blank, longer than "
                        + "64 characters or carries control characters"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "JOB_ADMISSION_GATE_CONFLICT: details.kind is TOKEN_MISMATCH or "
                        + "NOT_SUSPENDED")
    })
    @PostMapping("/resume")
    public ResponseEntity<ApiResponse<JobAdmissionGateResponse>> resumeAdmissionGate(
            @Valid @RequestBody JobAdmissionResumeRequest request) {
        return ResponseEntity.ok(ApiResponse.success(
                service.resumeAdmission(request.suspensionId()), "job admission resumed"));
    }
}
