package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

class SessionRunConcurrencyGateTest {
    private static final String SESSION_ID = "11111111-1111-1111-1111-111111111111";
    private static final String RUN_A = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
    private static final String RUN_B = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
    private static final String RUN_C = "cccccccc-cccc-cccc-cccc-cccccccccccc";
    private final ChatRunRepository runs = Mockito.mock(ChatRunRepository.class);
    private final UserQuestionRepository questions = Mockito.mock(UserQuestionRepository.class);
    private final ChatApprovalRepository approvals = Mockito.mock(ChatApprovalRepository.class);
    private final ConfigService config = Mockito.mock(ConfigService.class);
    private final RunDispatchQueue dispatchQueue = new RunDispatchQueue();
    private SessionRunConcurrencyGate gate() {
        return new SessionRunConcurrencyGate(runs, questions, approvals, dispatchQueue, config);
    }
    private void configuredCap(String value) {
        when(config.resolve(eq(SessionRunConcurrencyGate.CONFIG_DOMAIN),
                eq(SessionRunConcurrencyGate.CONFIG_KEY), any(), any())).thenReturn(value);
    }
    private ChatRun run(String runId, String status) {
        return new ChatRun(runId, SESSION_ID, "user-1", "ws-1", "idem-" + runId, "hash",
                "openai", "model", "workspace", status);
    }
    private void nonTerminalRuns(ChatRun... runsOfSession) {
        when(this.runs.findBySessionIdAndStatusIn(eq(SESSION_ID), any()))
                .thenReturn(List.of(runsOfSession));
    }
    private void waitingOnQuestion(String runId) {
        when(questions.existsByRunIdAndState(UUID.fromString(runId), "pending")).thenReturn(true);
    }
    private void waitingOnApproval(String runId) {
        ChatApproval live = new ChatApproval();
        when(approvals.findByRunIdAndStateIn(eq(runId), any())).thenReturn(List.of(live));
    }
    @Test
    void defaultsToTwoWhenTheKeyIsUnset() {
        configuredCap(null);
        assertEquals(2, gate().maxConcurrentRuns());
    }
    @Test
    void acceptsEveryValueInsideTheSchemaRange() {
        for (String value : List.of("1", "2", "3", "4")) {
            configuredCap(value);
            assertEquals(Integer.parseInt(value), gate().maxConcurrentRuns(), "value " + value);
        }
    }
    @Test
    void invalidOrOutOfRangeValuesFallBackToTheDefault() {
        for (String value : List.of("0", "5", "-1", "abc", "  ")) {
            configuredCap(value);
            assertEquals(2, gate().maxConcurrentRuns(), "value " + value);
        }
    }
    @Test
    void unreadableConfigFallsBackToTheDefault() {
        when(config.resolve(eq(SessionRunConcurrencyGate.CONFIG_DOMAIN),
                eq(SessionRunConcurrencyGate.CONFIG_KEY), any(), any()))
                .thenThrow(new IllegalStateException("config store unavailable"));
        assertEquals(2, gate().maxConcurrentRuns());
    }
    @Test
    void waitingRunsDoNotConsumeAdmissionSlots() {
        configuredCap("2");
        nonTerminalRuns(run(RUN_A, "running"), run(RUN_B, "running"), run(RUN_C, "running"));
        waitingOnQuestion(RUN_B);
        waitingOnApproval(RUN_C);
        assertEquals(1, gate().admissionOccupancy(SESSION_ID));
        assertDoesNotThrow(() -> gate().requireSlot(SESSION_ID),
                "a session with 1 executing + 2 waiting runs must still admit");
    }
    @Test
    void awaitingApprovalStatusItselfCountsAsWaiting() {
        configuredCap("2");
        nonTerminalRuns(run(RUN_A, "running"), run(RUN_B, "awaiting_approval"));
        assertEquals(1, gate().admissionOccupancy(SESSION_ID));
        assertTrue(gate().hasSlot(SESSION_ID));
    }
    @Test
    void executingRunsStillHitTheCap() {
        configuredCap("2");
        nonTerminalRuns(run(RUN_A, "running"), run(RUN_B, "streaming"));
        assertEquals(2, gate().admissionOccupancy(SESSION_ID));
        CpApiException error = assertThrows(CpApiException.class,
                () -> gate().requireSlot(SESSION_ID));
        assertEquals("CHAT_IN_PROGRESS", error.getCode());
        assertTrue(error.getMessage().contains("2"), "the refusal names the cap: " + error.getMessage());
        assertFalse(gate().hasSlot(SESSION_ID));
    }
    @Test
    void parkedRunsBlockAdmissionSoTheQueueCannotBeJumped() {
        configuredCap("2");
        nonTerminalRuns(run(RUN_A, "running"), run(RUN_B, "queued"));
        dispatchQueue.park(new RunDispatchQueue.Entry(RUN_B, SESSION_ID, java.time.Instant.now(),
                new RunDispatchQueue.QuestionResume(RUN_B, SESSION_ID, "q-1", "answer")));
        assertEquals(2, gate().admissionOccupancy(SESSION_ID));
        assertThrows(CpApiException.class, () -> gate().requireSlot(SESSION_ID));
        assertEquals(1, gate().executingCount(SESSION_ID));
    }
    @Test
    void aQueuedRunWithoutQueueMembershipIsNotParked() {
        configuredCap("2");
        nonTerminalRuns(run(RUN_A, "queued"));
        assertEquals(1, gate().admissionOccupancy(SESSION_ID));
        assertEquals(1, gate().executingCount(SESSION_ID), "not parked ⇒ counted as executing");
    }
    @Test
    void canResumeExcludesTheResumingRunItself() {
        configuredCap("2");
        nonTerminalRuns(run(RUN_A, "running"), run(RUN_B, "running"), run(RUN_C, "running"));
        assertFalse(gate().canResume(SESSION_ID, RUN_C));
        waitingOnApproval(RUN_B);
        assertTrue(gate().canResume(SESSION_ID, RUN_C));
    }
    @Test
    void canResumeIgnoresParkedRuns() {
        configuredCap("1");
        nonTerminalRuns(run(RUN_A, "running"), run(RUN_B, "queued"));
        dispatchQueue.park(new RunDispatchQueue.Entry(RUN_B, SESSION_ID, java.time.Instant.now(),
                new RunDispatchQueue.QuestionResume(RUN_B, SESSION_ID, "q-1", "answer")));
        assertTrue(gate().canResume(SESSION_ID, RUN_A));
        assertFalse(gate().canResume(SESSION_ID, RUN_B));
    }
    @Test
    void capOneRejectsTheSecondInFlightRun() {
        configuredCap("1");
        nonTerminalRuns(run(RUN_A, "running"));
        CpApiException error = assertThrows(CpApiException.class,
                () -> gate().requireSlot(SESSION_ID));
        assertEquals("CHAT_IN_PROGRESS", error.getCode());
    }
}
