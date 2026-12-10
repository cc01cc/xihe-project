package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PLAN-0489 T1.3：session_wakeup 适配——target_gone（404 归并）、busy→follow-up
 * 既有入队路径、空闲会话（决策 #7）创建 origin=scheduled 载体并触发 headless
 * 分派事件、enqueue 冲突原样传播。
 */
class SessionWakeupServiceTest {

    private static final String SESSION_ID = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
    private static final String USER_ID = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
    private static final String WORKSPACE_ID = "cccccccc-cccc-cccc-cccc-cccccccccccc";
    private static final String BRANCH_ID = "dddddddd-dddd-dddd-dddd-dddddddddddd";
    private static final String RUN_ID = "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee";
    private static final java.util.UUID PRINCIPAL_ID =
            java.util.UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");
    private static final java.util.UUID PARTICIPANT_ID =
            java.util.UUID.fromString("11111111-1111-1111-1111-111111111111");

    private SessionService sessionService;
    private ChatRunRepository chatRunRepository;
    private SessionFollowUpItemRepository followUpItemRepository;
    private FollowUpQueueService followUpQueueService;
    private BranchPathService branchPathService;
    private ChatSubmissionService chatSubmissionService;
    private ApplicationEventPublisher eventPublisher;
    private com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipantService;
    private SessionWakeupService service;

    @BeforeEach
    void setUp() {
        sessionService = Mockito.mock(SessionService.class);
        chatRunRepository = Mockito.mock(ChatRunRepository.class);
        followUpItemRepository = Mockito.mock(SessionFollowUpItemRepository.class);
        followUpQueueService = Mockito.mock(FollowUpQueueService.class);
        branchPathService = Mockito.mock(BranchPathService.class);
        chatSubmissionService = Mockito.mock(ChatSubmissionService.class);
        eventPublisher = Mockito.mock(ApplicationEventPublisher.class);
        sessionParticipantService =
                Mockito.mock(com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService.class);
        service = new SessionWakeupService(sessionService, chatRunRepository,
                followUpItemRepository, followUpQueueService, branchPathService,
                chatSubmissionService, eventPublisher, new ObjectMapper(), sessionParticipantService);
        when(followUpItemRepository.countBySessionIdAndStatusIn(anyString(), anyCollection()))
                .thenReturn(0L);
        when(sessionParticipantService.responderPrincipalIdFor(
                java.util.UUID.fromString(SESSION_ID), null)).thenReturn(PRINCIPAL_ID);
        when(sessionParticipantService.participantIdForPrincipal(
                java.util.UUID.fromString(SESSION_ID), PRINCIPAL_ID))
                .thenReturn(java.util.Optional.of(PARTICIPANT_ID));
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void missing_session_maps_to_target_gone() {
        when(sessionService.requireCurrent(anyString(), anyString(), anyString()))
                .thenThrow(new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "gone"));

        assertThrows(SessionWakeupService.TargetGoneException.class,
                () -> service.wakeup(SESSION_ID, USER_ID, WORKSPACE_ID, "hi", "sched-wakeup-1"));
    }

    @Test
    void non_not_found_conflict_propagates_unchanged() {
        when(sessionService.requireCurrent(anyString(), anyString(), anyString()))
                .thenThrow(new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING", "deleting"));

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.wakeup(SESSION_ID, USER_ID, WORKSPACE_ID, "hi", "sched-wakeup-1"));
        assertEquals("SESSION_DELETING", error.getCode());
    }

    @Test
    void free_session_creates_scheduled_run_and_requests_dispatch() {
        Session session = new Session(WORKSPACE_ID, USER_ID, "wakeup target");
        when(sessionService.requireCurrent(SESSION_ID, USER_ID, WORKSPACE_ID)).thenReturn(session);
        when(branchPathService.ensureRootBranchId(SESSION_ID)).thenReturn(BRANCH_ID);
        when(chatSubmissionService.tryCreateScheduled(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), any(), any(), eq("none"), any(), any(),
                any(), anyString(), eq("hi"), eq("[]"), eq(List.of()), eq(PARTICIPANT_ID.toString()),
                eq(com.cc01cc.p.xihe.cp.chat.entity.Message.VISIBILITY_INTERNAL)))
                .thenAnswer(invocation -> {
                    String runId = invocation.getArgument(0);
                    ChatRun scheduledRun = new ChatRun(runId, SESSION_ID, USER_ID, WORKSPACE_ID,
                            "sched-wakeup-1", "hash", null, null, "none", "accepted");
                    scheduledRun.setOrigin(ChatRun.ORIGIN_SCHEDULED);
                    Message userMessage = new Message(SESSION_ID, MessageRole.USER, "hi");
                    return java.util.Optional.of(new ChatSubmissionService.Submission(scheduledRun, userMessage));
                });

        SessionWakeupService.WakeupResult result =
                service.wakeup(SESSION_ID, USER_ID, WORKSPACE_ID, "hi", "sched-wakeup-1");

        assertTrue(result.started());
        ArgumentCaptor<String> runIdCaptor = ArgumentCaptor.forClass(String.class);
        verify(chatSubmissionService).tryCreateScheduled(runIdCaptor.capture(), eq(SESSION_ID), eq(USER_ID),
                eq(WORKSPACE_ID), eq(BRANCH_ID), eq("sched-wakeup-1"), anyString(), any(), any(),
                eq("none"), any(), any(), isNull(), anyString(), eq("hi"), eq("[]"), eq(List.of()),
                eq(PARTICIPANT_ID.toString()), eq(com.cc01cc.p.xihe.cp.chat.entity.Message.VISIBILITY_INTERNAL));
        assertEquals(runIdCaptor.getValue(), result.runId().toString(),
                "started runId must be the persisted scheduled carrier");
        verify(eventPublisher).publishEvent(new ScheduledRunDispatchRequestedEvent(SESSION_ID,
                runIdCaptor.getValue()));
        verify(followUpQueueService, never()).enqueue(anyString(), anyString(), anyString(),
                anyString(), any());
        assertNull(TenantContext.getUserId(), "idle start path must not leak tenant context");
    }

    @Test
    void free_session_cap_reached_defers_into_the_follow_up_queue() {
        // PLAN-0645 D45-06: a full per-Session run cap keeps the frozen "deferred = 顺延入队"
        // semantics — the wake itself must never fail because the Session is busy.
        Session session = new Session(WORKSPACE_ID, USER_ID, "wakeup target");
        when(sessionService.requireCurrent(SESSION_ID, USER_ID, WORKSPACE_ID)).thenReturn(session);
        when(branchPathService.ensureRootBranchId(SESSION_ID)).thenReturn(BRANCH_ID);
        when(chatSubmissionService.tryCreateScheduled(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(),
                anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(java.util.Optional.empty());

        SessionWakeupService.WakeupResult result =
                service.wakeup(SESSION_ID, USER_ID, WORKSPACE_ID, "hi", "sched-wakeup-1");

        assertFalse(result.started());
        verify(followUpQueueService).enqueue(eq(SESSION_ID), eq(USER_ID), eq(WORKSPACE_ID),
                eq("sched-wakeup-1"), any(FollowUpCreateRequest.class));
        verify(eventPublisher, never()).publishEvent(any(ScheduledRunDispatchRequestedEvent.class));
        assertNull(TenantContext.getUserId(), "tenant context must be cleared after enqueue");
    }

    /** BL-283: only CHAT_IN_PROGRESS is turned into a value — real failures still propagate. */
    @Test
    void a_real_admission_failure_still_propagates_and_is_not_deferred() {
        Session session = new Session(WORKSPACE_ID, USER_ID, "wakeup target");
        when(sessionService.requireCurrent(SESSION_ID, USER_ID, WORKSPACE_ID)).thenReturn(session);
        when(branchPathService.ensureRootBranchId(SESSION_ID)).thenReturn(BRANCH_ID);
        when(chatSubmissionService.tryCreateScheduled(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(),
                anyString(), anyString(), anyString(), any(), any(), any()))
                .thenThrow(new IllegalStateException("database is down"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.wakeup(SESSION_ID, USER_ID, WORKSPACE_ID, "hi", "sched-wakeup-1"));

        assertEquals("database is down", failure.getMessage());
        verify(followUpQueueService, never()).enqueue(anyString(), anyString(), anyString(), anyString(),
                any(FollowUpCreateRequest.class));
    }

    @Test
    void a_run_in_flight_no_longer_defers_the_wake() {
        // PLAN-0645 D45-06: the old "busy" precheck called existsBySessionIdAndStatusIn and deferred
        // every wake of a Session whose root run was still streaming (PLAN-0630 T5b.4 step 3). The
        // cap is now enforced inside admission, so the wake starts and never probes that read model.
        Session session = new Session(WORKSPACE_ID, USER_ID, "wakeup target");
        when(sessionService.requireCurrent(SESSION_ID, USER_ID, WORKSPACE_ID)).thenReturn(session);
        when(branchPathService.ensureRootBranchId(SESSION_ID)).thenReturn(BRANCH_ID);
        when(chatSubmissionService.tryCreateScheduled(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), any(), any(), eq("none"), any(), any(),
                any(), anyString(), eq("wake up"), eq("[]"), eq(List.of()),
                eq(PARTICIPANT_ID.toString()), eq(com.cc01cc.p.xihe.cp.chat.entity.Message.VISIBILITY_INTERNAL)))
                .thenAnswer(invocation -> {
                    String runId = invocation.getArgument(0);
                    ChatRun scheduledRun = new ChatRun(runId, SESSION_ID, USER_ID, WORKSPACE_ID,
                            "sched-wakeup-1", "hash", null, null, "none", "accepted");
                    scheduledRun.setOrigin(ChatRun.ORIGIN_SCHEDULED);
                    Message userMessage = new Message(SESSION_ID, MessageRole.USER, "wake up");
                    return java.util.Optional.of(new ChatSubmissionService.Submission(scheduledRun, userMessage));
                });

        SessionWakeupService.WakeupResult result =
                service.wakeup(SESSION_ID, USER_ID, WORKSPACE_ID, "wake up", "sched-wakeup-1");

        assertTrue(result.started());
        verify(chatRunRepository, never()).existsBySessionIdAndStatusIn(anyString(), anyCollection());
        verify(followUpQueueService, never()).enqueue(anyString(), anyString(), anyString(),
                anyString(), any());
    }

    @Test
    void outstanding_queue_defers_through_follow_up_enqueue() {
        when(followUpItemRepository.countBySessionIdAndStatusIn(eq(SESSION_ID), anyCollection()))
                .thenReturn(2L);
        when(branchPathService.ensureRootBranchId(SESSION_ID)).thenReturn(BRANCH_ID);

        SessionWakeupService.WakeupResult result =
                service.wakeup(SESSION_ID, USER_ID, WORKSPACE_ID, "wake up", "sched-wakeup-1");

        assertFalse(result.started());
        verify(followUpQueueService).enqueue(eq(SESSION_ID), eq(USER_ID), eq(WORKSPACE_ID),
                eq("sched-wakeup-1"), any(FollowUpCreateRequest.class));
    }

    @Test
    void enqueue_receives_task_identity_as_tenant_context_during_call() {
        when(followUpItemRepository.countBySessionIdAndStatusIn(eq(SESSION_ID), anyCollection()))
                .thenReturn(1L);
        when(branchPathService.ensureRootBranchId(SESSION_ID)).thenReturn(BRANCH_ID);
        AtomicReference<String> seenUser = new AtomicReference<>();
        AtomicReference<String> seenWorkspace = new AtomicReference<>();
        doAnswer(invocation -> {
            seenUser.set(TenantContext.getUserId());
            seenWorkspace.set(TenantContext.getWorkspaceId());
            return null;
        }).when(followUpQueueService).enqueue(anyString(), anyString(), anyString(), anyString(), any());

        service.wakeup(SESSION_ID, USER_ID, WORKSPACE_ID, "hi", "sched-wakeup-1");

        assertEquals(USER_ID, seenUser.get());
        assertEquals(WORKSPACE_ID, seenWorkspace.get());
        assertNull(TenantContext.getUserId());
    }

    @Test
    void enqueue_conflict_propagates_for_dispatcher_classification() {
        when(followUpItemRepository.countBySessionIdAndStatusIn(eq(SESSION_ID), anyCollection()))
                .thenReturn(1L);
        when(branchPathService.ensureRootBranchId(SESSION_ID)).thenReturn(BRANCH_ID);
        when(followUpQueueService.enqueue(anyString(), anyString(), anyString(), anyString(), any()))
                .thenThrow(new CpApiException(HttpStatus.CONFLICT, "FOLLOW_UP_QUEUE_FULL", "full"));

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.wakeup(SESSION_ID, USER_ID, WORKSPACE_ID, "hi", "sched-wakeup-1"));
        assertEquals("FOLLOW_UP_QUEUE_FULL", error.getCode());
        assertNull(TenantContext.getUserId(), "tenant context must be cleared on failure");
    }
}
