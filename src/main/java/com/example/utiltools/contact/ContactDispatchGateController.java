package com.example.utiltools.contact;

import com.example.utiltools.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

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
 *
 * <p>REQ-01 / REQ-05 (this task): the same surface exposes <em>per-client</em> gates addressed by
 * an operator-supplied selector {@code submissionId} — {@code POST /clients} opens one,
 * {@code GET /clients} lists the live ones and {@code POST /clients/{suspensionId}/resume} retires
 * one with its exact token. No response and no conflict detail carries the normalized client key
 * (A-01), and the process-wide gate keeps precedence over every per-client gate.</p>
 */
@Tag(name = "Contact Dispatch Gate",
        description = "Process-wide and per-client, token-fenced suspension gates for new contact "
                + "dispatch admissions; neither a response nor a conflict detail carries the "
                + "normalized client key")
@Validated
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

    @Operation(summary = "Suspend new contact dispatch admissions for one client",
            description = "Resolves the operator-supplied selector submissionId to its normalized "
                    + "client identity under the submission registry lock and opens one gate for "
                    + "that client: every later submit, retry, redrive and due automatic retry for "
                    + "that client answers 409 CONTACT_DISPATCH_SUSPENDED until the gate is resumed "
                    + "with the returned suspensionId. The response and every conflict detail carry "
                    + "no normalized client key. Already-admitted QUEUED/DISPATCHING attempts keep "
                    + "dispatching, heartbeat, cancel and expire (drain, never drop), and neither "
                    + "this route nor its refusals rewrite a submission row or write an audit "
                    + "journal entry. A per-client gate cannot be opened while the process-wide "
                    + "gate is active.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "CONTACT_CLIENT_DISPATCH_GATE_SNAPSHOT of the newly opened gate: "
                        + "suspended, suspensionId, submissionId, suspendedAt and reason, and no "
                        + "client key"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR: the selector submissionId is missing, blank, "
                        + "longer than 64 characters or carries control characters, or the reason "
                        + "is missing, blank, longer than 200 characters or carries control "
                        + "characters"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                description = "CONTACT_SUBMISSION_NOT_FOUND: the selector submission does not "
                        + "exist, was evicted or was purged"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "CONTACT_DISPATCH_GATE_CONFLICT: details.kind is "
                        + "PROCESS_WIDE_GATE_ACTIVE, ALREADY_SUSPENDED or "
                        + "CLIENT_GATE_CAPACITY_EXCEEDED; nothing is mutated and no client key is "
                        + "disclosed")
    })
    @PostMapping("/clients")
    public ResponseEntity<ApiResponse<ContactClientDispatchGateResponse>> suspendClient(
            @Valid @RequestBody ContactClientDispatchSuspendRequest request) {
        return ResponseEntity.ok(ApiResponse.success(
                service.suspendClientDispatch(request.submissionId(), request.reason()),
                "client contact dispatch suspended"));
    }

    @Operation(summary = "List the live per-client contact dispatch suspension gates",
            description = "Returns the live per-client gates oldest first, bounded by "
                    + "utiltools.contact.max-client-dispatch-gates (default 100). The read mutates "
                    + "nothing, gates nothing, writes no audit journal entry and carries no "
                    + "normalized client key.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "CONTACT_CLIENT_DISPATCH_GATE_SNAPSHOT list: suspended, "
                        + "suspensionId, submissionId, suspendedAt and reason per live gate; empty "
                        + "while no per-client gate is open")
    })
    @GetMapping("/clients")
    public ResponseEntity<ApiResponse<List<ContactClientDispatchGateResponse>>> clientGates() {
        return ResponseEntity.ok(ApiResponse.success(service.clientDispatchGates()));
    }

    @Operation(summary = "Resume new contact dispatch admissions for one client",
            description = "Retires one per-client gate only when the path carries its exact live "
                    + "suspensionId. A stale or foreign token answers 409 "
                    + "CONTACT_DISPATCH_GATE_CONFLICT with details.kind TOKEN_MISMATCH and a "
                    + "resume while no per-client gate is open answers NOT_SUSPENDED, both without "
                    + "mutation; the retired token is dropped, so it can never release another "
                    + "client's gate. The echo carries no normalized client key, rewrites no "
                    + "submission row and writes no audit journal entry.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                description = "CONTACT_CLIENT_DISPATCH_GATE_SNAPSHOT of the retired gate "
                        + "(suspended=false, no token retained)"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "VALIDATION_ERROR: the suspensionId is missing, blank, longer than "
                        + "64 characters or carries control characters"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                description = "CONTACT_DISPATCH_GATE_CONFLICT: details.kind is TOKEN_MISMATCH or "
                        + "NOT_SUSPENDED; nothing is mutated and no client key is disclosed")
    })
    @PostMapping("/clients/{suspensionId}/resume")
    public ResponseEntity<ApiResponse<ContactClientDispatchGateResponse>> resumeClient(
            @PathVariable("suspensionId")
            @NotBlank(message = "suspensionId is required")
            @Size(max = ContactSubmissionService.MAX_DISPATCH_SUSPENSION_ID_LENGTH,
                    message = "suspensionId must be 1..64 characters")
            @Pattern(regexp = "[^\\p{Cntrl}]*",
                    message = "suspensionId must be 1..64 printable characters")
            String suspensionId) {
        return ResponseEntity.ok(ApiResponse.success(
                service.resumeClientDispatch(suspensionId), "client contact dispatch resumed"));
    }
}
