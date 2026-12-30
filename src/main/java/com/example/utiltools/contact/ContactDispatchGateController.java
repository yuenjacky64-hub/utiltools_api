package com.example.utiltools.contact;

import com.example.utiltools.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator routes for the process-wide contact dispatch suspension gate (REQ-01 / REQ-05):
 * {@code GET} reads the live gate snapshot, {@code POST /suspend} closes the gate and
 * {@code POST /resume} reopens it with the exact active {@code suspensionId}.
 *
 * <p>The gate only fences <em>new</em> admissions — a submit, a retry, a redrive and a due
 * automatic retry are refused with {@code 409 CONTACT_DISPATCH_SUSPENDED} (REQ-02 / REQ-03) —
 * while already-admitted {@code QUEUED} / {@code DISPATCHING} attempts keep dispatching,
 * heartbeating, cancelling and being reaped, and deadline expiry and lease reaping continue
 * untouched (REQ-04). Neither route rewrites a submission row and neither route writes an audit
 * journal entry (INV-G2).</p>
 *
 * <p>The suspend and resume bodies are validated before the gate is touched: a missing, blank,
 * oversized or control-character reason answers {@code 400 VALIDATION_ERROR}, a duplicate suspend
 * or a resume with a missing, stale or wrong token answers {@code 409
 * CONTACT_DISPATCH_GATE_CONFLICT}, and no refusal mutates the gate snapshot.</p>
 */
@Tag(name = "Contact Dispatch Gate",
        description = "Process-wide, token-fenced suspension gate for new contact dispatch admissions")
@RestController
@RequestMapping("/api/v1/utils/contact/dispatch")
public class ContactDispatchGateController {

    private final ContactSubmissionService service;

    public ContactDispatchGateController(ContactSubmissionService service) {
        this.service = service;
    }

    @Operation(summary = "Read the process-wide contact dispatch suspension gate",
            description = "Returns the live gate snapshot: suspended=false with null components "
                    + "while the gate is released, or suspended=true with the active "
                    + "suspensionId, suspendedAt and reason while it is closed. The read mutates "
                    + "nothing, gates nothing and writes no audit journal entry.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "CONTACT_DISPATCH_GATE_SNAPSHOT: suspended, suspensionId, "
                        + "suspendedAt and reason")
    })
    @GetMapping
    public ResponseEntity<ApiResponse<ContactDispatchGateResponse>> gate() {
        return ResponseEntity.ok(ApiResponse.success(service.dispatchGate()));
    }

    @Operation(summary = "Suspend new contact dispatch admissions process-wide",
            description = "Closes the admission gate under the submission registry lock: every "
                    + "new submit, retry, redrive and due automatic retry answers 409 "
                    + "CONTACT_DISPATCH_SUSPENDED until the gate is resumed with the returned "
                    + "suspensionId. Already-admitted QUEUED/DISPATCHING attempts keep "
                    + "dispatching, heartbeat, cancel and expire, and no submission row is "
                    + "rewritten by the suspend itself. A second suspend while the gate is closed "
                    + "is a 409 CONTACT_DISPATCH_GATE_CONFLICT that leaves the gate unchanged.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "CONTACT_DISPATCH_GATE_SNAPSHOT of the newly closed gate, "
                        + "including the release token"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR: the reason is missing, blank, longer than 200 "
                        + "characters or carries control characters"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "CONTACT_DISPATCH_GATE_CONFLICT: the gate is already suspended")
    })
    @PostMapping("/suspend")
    public ResponseEntity<ApiResponse<ContactDispatchGateResponse>> suspend(
            @Valid @RequestBody ContactDispatchSuspendRequest request) {
        return ResponseEntity.ok(ApiResponse.success(service.suspendDispatch(request.reason()),
                "contact dispatch suspended"));
    }

    @Operation(summary = "Resume new contact dispatch admissions with the active token",
            description = "Reopens the admission gate only when the body carries the exact "
                    + "active suspensionId. A stale or unknown token is a 409 "
                    + "CONTACT_DISPATCH_GATE_CONFLICT that leaves the active suspension in "
                    + "place, and a resume with no gate active is the same 409 without a "
                    + "mutation. Once resumed, deferred automatic retries are admitted at their "
                    + "next backoff slot and no submission row was rewritten by the move.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "CONTACT_DISPATCH_GATE_SNAPSHOT of the released gate "
                        + "(suspended=false, no token retained)"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR: the suspensionId is missing, blank or longer "
                        + "than 64 characters"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "CONTACT_DISPATCH_GATE_CONFLICT: stale or unknown suspensionId, or "
                        + "no gate is active")
    })
    @PostMapping("/resume")
    public ResponseEntity<ApiResponse<ContactDispatchGateResponse>> resume(
            @Valid @RequestBody ContactDispatchResumeRequest request) {
        return ResponseEntity.ok(ApiResponse.success(
                service.resumeDispatch(request.suspensionId()), "contact dispatch resumed"));
    }
}
