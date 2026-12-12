package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.scheduling.TaskScheduler;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

class ChatRunDispatchDrainServiceTest {
    private static final String SESSION = "11111111-1111-1111-1111-111111111111";
    private static final String RUN_A = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
    private static final String RUN_B = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
    private static final String RUN_C = "cccccccc-cccc-cccc-cccc-cccccccccccc";
    private final ChatRunRepository runs = Mockito.mock(ChatRunRepository.class);
    private final UserQuestionRepository questions = Mockito.mock(UserQuestionRepository.class);
    private final ChatApprovalRepository approvals = Mockito.mock(ChatApprovalRepository.class);
    private final ConfigService config = Mockito.mock(ConfigService.class);
    private final RunDispatchQueue queue = new RunDispatchQueue();
    private final ChatRunDispatchQueueService queueService =
            Mockito.mock(ChatRunDispatchQueueService.class);
    private final ApprovalService approvalService = Mockito.mock(ApprovalService.class);
    private final TaskScheduler taskScheduler = Mockito.mock(TaskScheduler.class);
    private final SpawnJoinDispatcher spawnJoinDispatcher = Mockito.mock(SpawnJoinDispatcher.class);
    private ChatRunDispatchDrainService drain() {
        SessionRunConcurrencyGate gate = new SessionRunConcurrencyGate(
                runs, questions, approvals, queue, config);
        return new ChatRunDispatchDrainService(
                gate, queue, queueService, approvalService, taskScheduler, spawnJoinDispatcher);
    }
    private void cap(String value) {
        when(config.resolve(eq(SessionRunConcurrencyGate.CONFIG_DOMAIN),
                eq(SessionRunConcurrencyGate.CONFIG_KEY), any(), any())).thenReturn(value);
    }
    private ChatRun run(String runId, String status) {
        return new ChatRun(runId, SESSION, "user-1", "ws-1", "idem-" + runId, "hash",
                "openai", "model", "workspace", status);
    }
    private void nonTerminal(ChatRun... runsOfSession) {
        when(runs.findBySessionIdAndStatusIn(eq(SESSION), any())).thenReturn(List.of(runsOfSession));
    }
    private RunDispatchQueue.Entry questionEntry(String runId) {
        return new RunDispatchQueue.Entry(runId, SESSION, Instant.now(),
                new RunDispatchQueue.QuestionResume(runId, SESSION, "q-" + runId, "answer"));
    }
    private void parked(String runId) {
        queue.park(questionEntry(runId));
        when(queueService.removeParked(runId)).thenReturn(true);
    }
    @Test
    void drainDoesNothingWhileTheSessionIsAtItsCap() {
        cap("2");
        nonTerminal(run(RUN_A, "running"), run(RUN_B, "running"), run(RUN_C, "queued"));
        parked(RUN_C);
        drain().drain(SESSION);
        assertEquals(1, queue.parkedCount(SESSION), "no slot ⇒ the entry stays parked, nothing resumed");
        assertEquals(0, queue.position(SESSION, RUN_C), "the head stays parked, still in position 0");
        Mockito.verifyNoInteractions(queueService);
    }
    @Test
    void drainResumesExactlyAsManyQueuedRunsAsTheFreeSlotsAllow() {
        cap("2");
        nonTerminal(run(RUN_A, "running"), run(RUN_B, "queued"), run(RUN_C, "queued"));
        parked(RUN_B);
        parked(RUN_C);
        drain().drain(SESSION);
        Mockito.verify(queueService).resumeQuestionNow(
                Mockito.argThat(payload -> RUN_B.equals(payload.runId())));
        assertEquals(0, queue.position(SESSION, RUN_C), "C moved up to the head, not resumed");
    }
    @Test
    void drainStopsAsSoonAsTheExecutingCountReachesTheCap() {
        cap("1");
        nonTerminal(run(RUN_B, "queued"));
        parked(RUN_B);
        when(runs.findBySessionIdAndStatusIn(eq(SESSION), any()))
                .thenReturn(List.of(run(RUN_B, "queued")), List.of(run(RUN_B, "running")));
        drain().drain(SESSION);
        assertEquals(1, Mockito.mockingDetails(queueService).getInvocations().size(),
                "cap=1 must resume exactly one run per drain");
        assertEquals(0, queue.parkedCount(SESSION));
    }
    @Test
    void drainResumesTheHeadOnlyAndNeverSkipsAhead() {
        cap("1");
        nonTerminal(run(RUN_A, "queued"), run(RUN_B, "queued"));
        parked(RUN_A);
        parked(RUN_B);
        drain().drain(SESSION);
        Mockito.verify(queueService).resumeQuestionNow(
                Mockito.argThat(payload -> RUN_A.equals(payload.runId())));
        Mockito.verify(queueService, Mockito.never()).resumeQuestionNow(
                Mockito.argThat(payload -> RUN_B.equals(payload.runId())));
    }
    @Test
    void drainDispatchesAnApprovalEntryThroughTheApprovalService() {
        cap("2");
        nonTerminal(run(RUN_A, "queued"));
        ApprovalDecision decision = new ApprovalDecision(
                ApprovalDecision.Kind.ONCE, null, null, null, null);
        queue.park(new RunDispatchQueue.Entry(RUN_A, SESSION, Instant.now(),
                new RunDispatchQueue.ApprovalResume(RUN_A, SESSION,
                        "22222222-2222-2222-2222-222222222222",
                        "33333333-3333-3333-3333-333333333333",
                        "44444444-4444-4444-4444-444444444444", decision)));
        drain().drain(SESSION);
        Mockito.verify(approvalService).replayQueuedDecision(
                eq("22222222-2222-2222-2222-222222222222"),
                eq("33333333-3333-3333-3333-333333333333"),
                eq("44444444-4444-4444-4444-444444444444"), any());
        assertEquals(0, queue.parkedCount(SESSION));
    }
    @Test
    void failedResumeRequeuesAndSchedulesABoundedRetry() {
        cap("2");
        nonTerminal(run(RUN_A, "queued"));
        parked(RUN_A);
        Mockito.doThrow(new IllegalStateException("agent unreachable"))
                .when(queueService).resumeQuestionNow(any());
        drain().drain(SESSION);
        assertTrue(queue.isParked(SESSION, RUN_A), "failed resume stays parked at the head");
        Mockito.verify(taskScheduler).schedule(any(Runnable.class), any(Instant.class));
    }
    @Test
    void terminalEventTriggersTheDrain() {
        cap("2");
        nonTerminal(run(RUN_A, "queued"));
        parked(RUN_A);
        drain().onRunTerminalized(new ChatRunTerminalizedEvent(SESSION, "run-x", "succeeded", null));
        assertEquals(0, queue.parkedCount(SESSION), "the terminal event is the drain trigger");
        assertFalse(queue.isParked(SESSION, RUN_A));
        assertTrue(Mockito.mockingDetails(queueService).getInvocations().size() >= 1);
    }
    @Test
    void spawnJoinCheckpointRefusalStaysParkedForRetry() {
        cap("2");
        nonTerminal(run(RUN_A, "queued"));
        queue.park(spawnJoinEntry());
        when(spawnJoinDispatcher.dispatch(any()))
                .thenReturn(SpawnJoinDispatcher.Outcome.refused("checkpoint_missing"));
        drain().drain(SESSION);
        assertTrue(queue.isParked(SESSION, RUN_A), "a missing checkpoint is transient, not a lost wakeup");
        Mockito.verify(taskScheduler).schedule(any(Runnable.class), any(Instant.class));
    }
    @Test
    void spawnJoinPermanentRefusalDropsTheStaleEntry() {
        cap("2");
        nonTerminal(run(RUN_A, "queued"));
        queue.park(spawnJoinEntry());
        when(spawnJoinDispatcher.dispatch(any()))
                .thenReturn(SpawnJoinDispatcher.Outcome.refused("run_missing"));
        drain().drain(SESSION);
        assertFalse(queue.isParked(SESSION, RUN_A), "a dead run must not spin the retry loop");
    }
    private RunDispatchQueue.Entry spawnJoinEntry() {
        SpawnJoinChildResult child = new SpawnJoinChildResult(
                "55555555-5555-4555-8555-555555555555", SESSION, RUN_A,
                "succeeded", "child", null, false);
        return new RunDispatchQueue.Entry(RUN_A, SESSION, Instant.now(),
                new RunDispatchQueue.SpawnJoinResume(RUN_A, SESSION, List.of(child)));
    }
}
