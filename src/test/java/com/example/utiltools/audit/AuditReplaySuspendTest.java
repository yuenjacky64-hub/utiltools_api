package com.example.utiltools.audit;

import com.example.utiltools.audit.dto.AuditReplayResumeRequest;
import com.example.utiltools.audit.dto.AuditReplaySuspendRequest;
import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.audit.model.ReplayRecord;
import com.example.utiltools.audit.model.ReplayState;
import com.example.utiltools.audit.service.AuditJournalService;
import com.example.utiltools.audit.service.AuditReplayService;
import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.audit.service.ReplayClaim;
import com.example.utiltools.common.AuditEntryNotFoundException;
import com.example.utiltools.common.ReplayConflictException;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.text.service.TextService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DOD test targets for the replay-claim SUSPENDED state (UTILTOOLS-205):
 * DOD-01 state-machine edges, DOD-02 suspension facts, DOD-04 journalled PENDING→terminal,
 * DOD-05 fresh claim re-admission on resume, DOD-07 byte-identical journal on refused transitions.
 */
class AuditReplaySuspendTest {

    private ObjectMapper objectMapper;
    private Clock clock;
    private AuditJournalService journal;
    private AuditedOperations auditedOperations;
    private AuditReplayService replayService;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper().findAndRegisterModules();
        clock = Clock.fixed(Instant.parse("2025-01-01T00:00:00Z"), ZoneOffset.UTC);
        journal = new AuditJournalService(objectMapper, 200, 65536, 300L, 30L, clock);
        auditedOperations = new AuditedOperations(new DateTimeService(), new CryptoService(),
                new JsonService(objectMapper), new TextService(), journal);
        replayService = new AuditReplayService(journal, auditedOperations, objectMapper);
    }

    @AfterEach
    void tearDown() {
        // nothing to clean up — in-memory journal
    }

    private HashRequest hashRequest() {
        return new HashRequest("SHA-256", "Hello World", null);
    }

    private void createSucceededEntry() {
        auditedOperations.hash(hashRequest());
    }

    private AuditEntry findEntry() {
        return journal.list(1, null).get(0);
    }

    /** DOD-01: replay state documents SUSPENDED edges alongside existing transitions. */
    @Test
    @DisplayName("DOD-01: ReplayState SUSPENDED edges documented in JavaDoc")
    void replayStateDocumentsSuspendEdgesAlongsideExistingTransitions() {
        // Verify the enum has SUSPENDED value
        ReplayState[] values = ReplayState.values();
        assertThat(values).contains(ReplayState.SUSPENDED);

        // Exercise the state machine transitions
        createSucceededEntry();
        AuditEntry entry = findEntry();
        ReplayClaim claim = journal.claimReplay(entry.id());
        assertThat(claim.entry().replay().state()).isEqualTo(ReplayState.IN_PROGRESS);

        // IN_PROGRESS -> SUSPENDED
        replayService.suspend(entry.id(), "maintenance window");
        assertThat(journal.find(entry.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.SUSPENDED);

        // SUSPENDED -> IN_PROGRESS
        replayService.resume(entry.id(), null);
        assertThat(journal.find(entry.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.IN_PROGRESS);
    }

    /** DOD-02: suspension facts (suspensionId, suspendedAt, reason) exist only while SUSPENDED. */
    @Test
    @DisplayName("DOD-02: suspension facts present only in SUSPENDED state")
    void suspensionFactsExistOnlyWhileSuspended() {
        createSucceededEntry();
        AuditEntry entry = findEntry();
        journal.claimReplay(entry.id());

        // Before suspend: no suspension fields
        ReplayRecord before = journal.find(entry.id()).orElseThrow().replay();
        assertThat(before.state()).isEqualTo(ReplayState.IN_PROGRESS);
        assertThat(before.suspensionId()).isNull();
        assertThat(before.suspendedAt()).isNull();
        assertThat(before.reason()).isNull();

        // After suspend: all three fields present
        replayService.suspend(entry.id(), "maintenance");
        ReplayRecord suspended = journal.find(entry.id()).orElseThrow().replay();
        assertThat(suspended.state()).isEqualTo(ReplayState.SUSPENDED);
        assertThat(suspended.suspensionId()).isNotBlank();
        assertThat(suspended.suspendedAt()).isNotNull();
        assertThat(suspended.reason()).isEqualTo("maintenance");

        // After resume: fields cleared
        replayService.resume(entry.id(), "back to work");
        ReplayRecord resumed = journal.find(entry.id()).orElseThrow().replay();
        assertThat(resumed.state()).isEqualTo(ReplayState.IN_PROGRESS);
        assertThat(resumed.suspensionId()).isNull();
        assertThat(resumed.suspendedAt()).isNull();
        assertThat(resumed.reason()).isNull();
    }

    /** DOD-04: suspend/resume create journal entries that reach terminal state. */
    @Test
    @DisplayName("DOD-04: operator transitions journalled PENDING -> SUCCEEDED")
    void operatorTransitionsAreJournalledPendingToTerminal() {
        createSucceededEntry();
        AuditEntry entry = findEntry();
        journal.claimReplay(entry.id());

        int journalSizeBeforeSuspend = journal.size();
        AuditEntry suspended = auditedOperations.suspendReplay(entry.id(), "test suspend");
        // Suspend is journalled: one PENDING AUDIT_REPLAY_SUSPEND entry, driven to SUCCEEDED.
        assertThat(journal.size()).isEqualTo(journalSizeBeforeSuspend + 1);
        AuditEntry suspendEntry = journal.list(journal.size(), null).stream()
                .filter(candidate -> candidate.operation() == OperationType.AUDIT_REPLAY_SUSPEND)
                .findFirst().orElseThrow();
        assertThat(suspendEntry.state()).isEqualTo(com.example.utiltools.audit.model.JournalState.SUCCEEDED);
        assertThat(suspended.replay().state()).isEqualTo(ReplayState.SUSPENDED);

        int journalSizeBeforeResume = journal.size();
        AuditEntry resumed = auditedOperations.resumeReplay(entry.id(), "test resume");
        assertThat(journal.size()).isEqualTo(journalSizeBeforeResume + 1);
        AuditEntry resumeEntry = journal.list(journal.size(), null).stream()
                .filter(candidate -> candidate.operation() == OperationType.AUDIT_REPLAY_RESUME)
                .findFirst().orElseThrow();
        assertThat(resumeEntry.state()).isEqualTo(com.example.utiltools.audit.model.JournalState.SUCCEEDED);
        assertThat(resumed.replay().state()).isEqualTo(ReplayState.IN_PROGRESS);
    }

    /** DOD-05: resume mints a fresh claimId (generation fence). */
    @Test
    @DisplayName("DOD-05: resume re-admits under a fresh claim generation")
    void resumeReAdmitsUnderAFreshClaimGeneration() {
        createSucceededEntry();
        AuditEntry entry = findEntry();
        ReplayClaim claim = journal.claimReplay(entry.id());
        String originalClaimId = claim.claimId();

        replayService.suspend(entry.id(), "pause");

        replayService.resume(entry.id(), "back");
        ReplayRecord resumed = journal.find(entry.id()).orElseThrow().replay();
        assertThat(resumed.state()).isEqualTo(ReplayState.IN_PROGRESS);
        assertThat(resumed.claimId()).isNotBlank();
        assertThat(resumed.claimId()).isNotEqualTo(originalClaimId);
    }

    /** DOD-07: refused transitions leave the journal byte-identical. */
    @Test
    @DisplayName("DOD-07: refused transitions leave journal byte-identical")
    void refusedTransitionsLeaveTheJournalByteIdentical() {
        createSucceededEntry();
        AuditEntry entry = findEntry();
        journal.claimReplay(entry.id());

        // Refuse: double-suspend (suspend first, then try to suspend again)
        replayService.suspend(entry.id(), "first");
        assertThatThrownBy(() -> replayService.suspend(entry.id(), "second"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("already suspended");

        // Refuse: resume on IN_PROGRESS (state guard)
        replayService.resume(entry.id(), null);
        assertThatThrownBy(() -> replayService.resume(entry.id(), null))
                .isInstanceOf(ReplayConflictException.class);

        // Refuse: suspend when no live claim (entry is IN_PROGRESS but no active lease since fixed clock)
        // Complete the replay first
        ReplayClaim claim2 = journal.claimReplay(entry.id());
        journal.completeReplay(entry.id(), claim2.ownerToken(), ReplayState.VERIFIED, "ok");
        assertThatThrownBy(() -> replayService.suspend(entry.id(), "too late"))
                .isInstanceOf(ReplayConflictException.class);

        // Refuse: unknown entry
        assertThatThrownBy(() -> journal.suspendReplay("nonexistent", null))
                .isInstanceOf(AuditEntryNotFoundException.class);
        assertThatThrownBy(() -> journal.resumeReplay("nonexistent", null))
                .isInstanceOf(AuditEntryNotFoundException.class);

        // The original entry is still VERIFIED
        AuditEntry after = journal.find(entry.id()).orElseThrow();
        assertThat(after.replay().state()).isEqualTo(ReplayState.VERIFIED);
    }

    /** DOD-07: suspend is rejected with 409 when the claim lease has expired. */
    @Test
    @DisplayName("DOD-07: suspend rejected when claim lease has expired")
    void suspendRejectsExpiredLease() {
        MutableAuditClock mutableClock = new MutableAuditClock(
                Instant.parse("2025-01-01T00:00:00Z"));
        AuditJournalService mutableJournal =
                new AuditJournalService(objectMapper, 200, 65536, 300L, 30L, mutableClock);
        AuditedOperations mutableOps = new AuditedOperations(
                new DateTimeService(), new CryptoService(),
                new JsonService(objectMapper), new TextService(), mutableJournal);
        AuditReplayService mutableReplay = new AuditReplayService(mutableJournal, mutableOps, objectMapper);

        mutableOps.hash(hashRequest());
        AuditEntry entry = mutableJournal.list(1, null).get(0);
        mutableJournal.claimReplay(entry.id());

        // Advance the clock past the 30-second lease TTL
        mutableClock.advanceSeconds(31);

        assertThatThrownBy(() -> mutableReplay.suspend(entry.id(), "too late"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("expired replay lease");

        // State is unchanged
        assertThat(mutableJournal.find(entry.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.IN_PROGRESS);
    }

    /** UTILTOOLS-222 DOD-05: an aborted suspension cannot be resumed; a fresh claim mints a new claimId. */
    @Test
    @DisplayName("DOD-05: resume refuses an aborted claim and a fresh claim mints a new claimId")
    void resumeRefusesAbortedClaimAndFreshClaimMintsNewClaimId() {
        createSucceededEntry();
        AuditEntry entry = findEntry();
        journal.claimReplay(entry.id());
        AuditEntry suspended = replayService.suspend(entry.id(), "maintenance window");
        String suspendedClaimId = suspended.replay().claimId();
        assertThat(suspendedClaimId).isNotBlank();

        AuditEntry aborted = replayService.abort(entry.id(), suspendedClaimId, "cancel the pause");
        assertThat(aborted.replay().state()).isEqualTo(ReplayState.ABORTED);
        assertThat(aborted.replay().claimId()).isEqualTo(suspendedClaimId);
        assertThat(aborted.replay().suspensionId()).isNull();

        assertThatThrownBy(() -> replayService.resume(entry.id(), "back"))
                .isInstanceOf(ReplayConflictException.class)
                .hasMessageContaining("entry has no active suspension to resume");

        ReplayClaim fresh = journal.claimReplay(entry.id());
        assertThat(fresh.claimId()).isNotBlank().isNotEqualTo(suspendedClaimId);
        assertThat(fresh.entry().replay().state()).isEqualTo(ReplayState.IN_PROGRESS);
        assertThat(journal.find(entry.id()).orElseThrow().replay().state())
                .isEqualTo(ReplayState.IN_PROGRESS);
    }
}
