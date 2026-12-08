package com.example.utiltools.audit;

import com.example.utiltools.audit.controller.AuditController;
import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JournalState;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.common.GlobalExceptionHandler;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.resilience.ResilienceConfig;
import com.example.utiltools.scheduling.MaintenanceTaskRejection;
import com.example.utiltools.text.service.TextService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * UTILTOOLS-198 (DOD-03): the operator read path for refusals.
 *
 * <p>{@code GET /api/v1/utils/audit/entries?operation=...} must narrow the journal to one operation,
 * compose that filter with {@code state}, and answer an unknown operation through the existing
 * {@code MethodArgumentTypeMismatchException} handler (400, no new error path). These assertions run
 * against the unmodified journal semantics, so they also guard against the compiler exhaustiveness
 * fix on the replay switch leaking into the listing filter.</p>
 */
@WebMvcTest(AuditController.class)
@Import({AuditTestSupport.class, AuditJournalService.class, AuditedOperations.class,
        AuditReplayService.class, CryptoService.class, DateTimeService.class, JsonService.class,
        TextService.class, ResilienceConfig.class, GlobalExceptionHandler.class})
@TestPropertySource(properties = {"utiltools.audit.max-entries=200", "utiltools.audit.max-replay-bytes=65536"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AuditJournalOperationFilterTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuditJournalService journal;

    @Test
    @DisplayName("?operation= narrows the listing to that operation (DOD-03)")
    void operationFilterReturnsOnlyMatchingEntries() throws Exception {
        seedSucceededReject("filter-reject-01");
        seedSucceededHash("filter-hash-01");

        mockMvc.perform(get("/api/v1/utils/audit/entries")
                        .param("operation", "MAINTENANCE_SCHEDULER_REJECT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].operation").value("MAINTENANCE_SCHEDULER_REJECT"))
                .andExpect(jsonPath("$.data[0].requestId").value("filter-reject-01"));

        mockMvc.perform(get("/api/v1/utils/audit/entries").param("operation", "CRYPTO_HASH"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].operation").value("CRYPTO_HASH"));
    }

    @Test
    @DisplayName("?state= and ?operation= compose in either order (DOD-03)")
    void stateAndOperationCompose() throws Exception {
        seedSucceededReject("compose-reject-01");
        String failedRejectId = journal.begin(OperationType.MAINTENANCE_SCHEDULER_REJECT,
                rejection(), "compose-reject-02").id();
        journal.fail(failedRejectId, "INTERNAL_SERVER_ERROR");
        seedSucceededHash("compose-hash-01");

        mockMvc.perform(get("/api/v1/utils/audit/entries")
                        .param("operation", "MAINTENANCE_SCHEDULER_REJECT")
                        .param("state", "SUCCEEDED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].state").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].requestId").value("compose-reject-01"));

        mockMvc.perform(get("/api/v1/utils/audit/entries")
                        .param("state", "FAILED")
                        .param("operation", "MAINTENANCE_SCHEDULER_REJECT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data[0].errorCode").value("INTERNAL_SERVER_ERROR"));

        // Same narrowing at the journal level, which is what the controller delegates to.
        List<AuditEntry> succeeded = journal.list(journal.maxEntries(), JournalState.SUCCEEDED,
                OperationType.MAINTENANCE_SCHEDULER_REJECT);
        assertThat(succeeded).allSatisfy(entry -> {
            assertThat(entry.operation()).isEqualTo(OperationType.MAINTENANCE_SCHEDULER_REJECT);
            assertThat(entry.state()).isEqualTo(JournalState.SUCCEEDED);
        });
        assertThat(succeeded).extracting(AuditEntry::requestId).containsExactly("compose-reject-01");
    }

    @Test
    @DisplayName("an unknown operation value is a 400 from the existing mismatch handler (DOD-03)")
    void unknownOperationIsBadRequest() throws Exception {
        mockMvc.perform(get("/api/v1/utils/audit/entries").param("operation", "NOT_AN_OPERATION"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("operation")));
    }

    @Test
    @DisplayName("an unset operation still lists the whole journal (DOD-03)")
    void noOperationFilterListsEverything() throws Exception {
        seedSucceededReject("unfiltered-reject-01");
        seedSucceededHash("unfiltered-hash-01");

        mockMvc.perform(get("/api/v1/utils/audit/entries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].operation").value("CRYPTO_HASH"))
                .andExpect(jsonPath("$.data[1].operation").value("MAINTENANCE_SCHEDULER_REJECT"));
    }

    private static MaintenanceTaskRejection rejection() {
        return new MaintenanceTaskRejection("maintenance-pass", 8, 0, 0, false);
    }

    private void seedSucceededReject(String requestId) {
        String id = journal.begin(OperationType.MAINTENANCE_SCHEDULER_REJECT, rejection(), requestId).id();
        journal.succeed(id, rejection());
    }

    private void seedSucceededHash(String requestId) {
        String id = journal.begin(OperationType.CRYPTO_HASH,
                new HashRequest("SHA-256", "abc", null), requestId).id();
        journal.succeed(id, new com.example.utiltools.crypto.dto.HashResponse("SHA-256", "abc", false));
    }
}
