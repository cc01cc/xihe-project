package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** task-2279: the wakeup must park childResults only after every child is terminal. */
class RunWakeupServiceSpawnJoinTest {

    private static final UUID PARENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID CHILD_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final String SESSION_ID = "33333333-3333-3333-3333-333333333333";
    private static final String TOOL_CALL_ID = "44444444-4444-4444-8444-444444444444";

    private ChatRunRepository chatRuns;
    private SpawnChildJoinProjection childJoins;
    private RunDispatchQueue queue;
    private RunWakeupService service;
    private ChatRun parent;

    @BeforeEach
    void setUp() {
        chatRuns = Mockito.mock(ChatRunRepository.class);
        childJoins = Mockito.mock(SpawnChildJoinProjection.class);
        queue = new RunDispatchQueue();
        parent = new ChatRun(PARENT_ID.toString(), SESSION_ID, "user-1", "ws-1",
                "idem-parent", "hash", "provider", "model", "workspace",
                RunWakeupService.AWAITING_CHILD_STATUS);
        parent.setAwaitingChildRunId(CHILD_ID.toString());
        parent.setAwaitingChildToolCallId(TOOL_CALL_ID);
        service = new RunWakeupService(chatRuns, Mockito.mock(ApplicationEventPublisher.class));
        ReflectionTestUtils.setField(service, "childJoins", childJoins);
        ReflectionTestUtils.setField(service, "dispatchQueue", queue);
        when(chatRuns.findById(PARENT_ID)).thenReturn(Optional.of(parent));
        when(childJoins.parentForChild(CHILD_ID.toString())).thenReturn(Optional.of(PARENT_ID));
        when(childJoins.hasProjection(PARENT_ID)).thenReturn(true);
    }

    @Test
    void lastChildTerminalParksTheDurableChildResults() {
        SpawnJoinChildResult result = childResult();
        when(childJoins.hasLiveChildren(PARENT_ID)).thenReturn(false);
        when(childJoins.childResultsForParent(PARENT_ID)).thenReturn(List.of(result));
        when(childJoins.claimLastChildWake(PARENT_ID)).thenReturn(true);

        assertEquals(RunWakeupService.WakeOutcome.WOKEN, service.wakeParentOfChild(CHILD_ID.toString()));

        verify(childJoins).claimLastChildWake(PARENT_ID);
        assertTrue(queue.isParked(SESSION_ID, PARENT_ID.toString()));
        RunDispatchQueue.Entry entry = queue.pollFirst(SESSION_ID);
        assertTrue(entry.payload() instanceof RunDispatchQueue.SpawnJoinResume);
        RunDispatchQueue.SpawnJoinResume resume = (RunDispatchQueue.SpawnJoinResume) entry.payload();
        assertEquals(PARENT_ID.toString(), resume.runId());
        assertEquals(List.of(result), resume.childResults());
    }

    @Test
    void oneLiveChildKeepsTheParentSuspended() {
        when(childJoins.hasLiveChildren(PARENT_ID)).thenReturn(true);

        assertEquals(RunWakeupService.WakeOutcome.STILL_WAITING, service.wakeParentOfChild(CHILD_ID.toString()));

        verify(childJoins, never()).claimLastChildWake(any());
        assertFalse(queue.isParked(SESSION_ID, PARENT_ID.toString()));
    }

    @Test
    void malformedJoinFailsClosedWithoutClaimingOrDispatching() {
        when(childJoins.hasLiveChildren(PARENT_ID)).thenReturn(false);
        when(childJoins.childResultsForParent(PARENT_ID)).thenThrow(
                new SpawnJoinChildResult.SpawnJoinValidationException("unknown toolCallId"));

        assertEquals(RunWakeupService.WakeOutcome.NO_WAKEUP, service.wakeParentOfChild(CHILD_ID.toString()));

        verify(childJoins, never()).claimLastChildWake(any());
        assertFalse(queue.isParked(SESSION_ID, PARENT_ID.toString()));
    }

    @Test
    void restartRearmsAnAwaitingParentWhoseChildrenAreAlreadyTerminal() {
        SpawnJoinChildResult result = childResult();
        when(childJoins.hasLiveChildren(PARENT_ID)).thenReturn(false);
        when(childJoins.childResultsForParent(PARENT_ID)).thenReturn(List.of(result));
        when(childJoins.claimLastChildWake(PARENT_ID)).thenReturn(true);

        assertEquals(RunWakeupService.WakeOutcome.WOKEN, service.reconcileAfterRestart(parent));

        assertTrue(queue.isParked(SESSION_ID, PARENT_ID.toString()));
        RunDispatchQueue.Entry entry = queue.pollFirst(SESSION_ID);
        assertTrue(entry.payload() instanceof RunDispatchQueue.SpawnJoinResume);
    }

    private static SpawnJoinChildResult childResult() {
        return new SpawnJoinChildResult(TOOL_CALL_ID, SESSION_ID, CHILD_ID.toString(),
                "succeeded", "child done", null, false);
    }
}
