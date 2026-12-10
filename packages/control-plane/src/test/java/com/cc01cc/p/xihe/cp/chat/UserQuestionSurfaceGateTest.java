package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1880: the ask gate when the SessionParticipant repository is wired (production shape).
 *
 * <p>The main {@link UserQuestionServiceTest} runs the no-Spring seam (participant gate skipped);
 * this class proves the real gate: a child run is admitted when the Session has a readable human
 * surface and the asking participant carries the run's responder principal, and is refused when
 * either half is missing.</p>
 */
class UserQuestionSurfaceGateTest {

    private static final String RUN_ID = "11111111-1111-1111-1111-111111111111";
    private static final String SESSION_ID = "55555555-5555-5555-5555-555555555555";
    private static final String USER_ID = "33333333-3333-3333-3333-333333333333";
    private static final String WORKSPACE_ID = "44444444-4444-4444-4444-444444444444";
    private static final String PARENT_RUN_ID = "77777777-7777-7777-7777-777777777777";
    private static final String AGENT_PRINCIPAL_ID = "88888888-8888-8888-8888-888888888888";
    private static final String PROMPT = "which env?";

    private static final PlatformTransactionManager TX_MANAGER = new PlatformTransactionManager() {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) { }

        @Override
        public void rollback(TransactionStatus status) { }
    };

    private final UserQuestionRepository questions = mock(UserQuestionRepository.class);
    private final ChatRunRepository runs = mock(ChatRunRepository.class);
    private final ChatApprovalRepository approvals = mock(ChatApprovalRepository.class);
    private final SessionRepository sessions = mock(SessionRepository.class);
    private final SessionReadAccess sessionReadAccess = mock(SessionReadAccess.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final UserQuestionAgentClient agentClient = mock(UserQuestionAgentClient.class);
    private final ChatRunDispatchQueueService dispatchQueue = mock(ChatRunDispatchQueueService.class);
    private final SessionParticipantRepository participants =
            mock(SessionParticipantRepository.class);

    private final UserQuestionService service = new UserQuestionService(questions, runs, approvals,
            sessions, agentClient, sessionReadAccess, audit, TX_MANAGER, dispatchQueue, null);

    @BeforeEach
    void wireSurfaceRepository() {
        ReflectionTestUtils.setField(service, "participantRepository", participants);
    }

    private ChatRun childRunWithResponder() {
        ChatRun child = new ChatRun(RUN_ID, SESSION_ID, USER_ID, WORKSPACE_ID,
                "idem-" + UUID.randomUUID(), "hash", "openai", "gpt-test", "workspace", "streaming");
        child.setParentRunId(PARENT_RUN_ID);
        child.setAgentPrincipalId(UUID.fromString(AGENT_PRINCIPAL_ID));
        return child;
    }

    private void stubSurfaceReadable(boolean readable) {
        Session session = mock(Session.class);
        when(session.getId()).thenReturn(UUID.fromString(SESSION_ID));
        when(session.isArchived()).thenReturn(false);
        when(sessions.findById(UUID.fromString(SESSION_ID))).thenReturn(Optional.of(session));
        when(sessionReadAccess.resolve(eq(USER_ID), eq(WORKSPACE_ID), eq(SESSION_ID)))
                .thenReturn(new SessionReadAccess.Resolved(session,
                        new SessionReadAccess.AccessDecision(readable, false, false)));
    }

    private SessionParticipant askingParticipant(String principalId) {
        SessionParticipant participant = mock(SessionParticipant.class);
        when(participant.getPrincipalKind()).thenReturn(SessionParticipant.KIND_AGENT);
        when(participant.getPrincipalId()).thenReturn(UUID.fromString(principalId));
        return participant;
    }

    @Test
    void admitsAChildRunWhenTheSessionHasAReadableHumanSurface() {
        stubSurfaceReadable(true);
        UUID askingId = UUID.randomUUID();
        SessionParticipant participant = askingParticipant(AGENT_PRINCIPAL_ID);
        when(participants.findByIdAndSessionId(askingId, UUID.fromString(SESSION_ID)))
                .thenReturn(Optional.of(participant));
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(childRunWithResponder()));
        when(approvals.findByRunIdAndStateIn(eq(RUN_ID), any())).thenReturn(List.of());
        when(questions.existsByRunIdAndState(UUID.fromString(RUN_ID), UserQuestion.STATE_PENDING))
                .thenReturn(false);
        when(questions.save(any(UserQuestion.class))).thenAnswer(call -> call.getArgument(0));

        UserQuestion saved = service.recordPending(SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID,
                PROMPT, null, askingId);

        assertEquals(UserQuestion.STATE_PENDING, saved.getState());
        assertEquals(askingId, saved.getAskedByParticipantId());
    }

    @Test
    void admitsARootRunWithTheSameSurfaceRule() {
        stubSurfaceReadable(true);
        UUID askingId = UUID.randomUUID();
        SessionParticipant participant = askingParticipant(AGENT_PRINCIPAL_ID);
        ChatRun root = childRunWithResponder();
        root.setParentRunId(null);
        when(participants.findByIdAndSessionId(askingId, UUID.fromString(SESSION_ID)))
                .thenReturn(Optional.of(participant));
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID))).thenReturn(Optional.of(root));
        when(approvals.findByRunIdAndStateIn(eq(RUN_ID), any())).thenReturn(List.of());
        when(questions.existsByRunIdAndState(UUID.fromString(RUN_ID), UserQuestion.STATE_PENDING))
                .thenReturn(false);
        when(questions.save(any(UserQuestion.class))).thenAnswer(call -> call.getArgument(0));

        UserQuestion saved = service.recordPending(SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID,
                PROMPT, null, askingId);

        assertEquals(UserQuestion.STATE_PENDING, saved.getState());
        assertEquals(askingId, saved.getAskedByParticipantId());
    }

    @Test
    void refusesAChildRunWhenTheHumanSurfaceIsUnreadable() {
        stubSurfaceReadable(false);
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(childRunWithResponder()));

        CpApiException refused = assertThrows(CpApiException.class, () -> service.recordPending(
                SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID, PROMPT, null, null));

        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertEquals("QUESTION_SURFACE_UNAVAILABLE", refused.getCode());
        verify(questions, never()).save(any());
    }

    @Test
    void refusesARootRunWhenTheHumanSurfaceIsUnreadable() {
        stubSurfaceReadable(false);
        ChatRun root = childRunWithResponder();
        root.setParentRunId(null);
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID))).thenReturn(Optional.of(root));

        CpApiException refused = assertThrows(CpApiException.class, () -> service.recordPending(
                SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID, PROMPT, null, null));

        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertEquals("QUESTION_SURFACE_UNAVAILABLE", refused.getCode());
        verify(questions, never()).save(any());
    }

    @Test
    void refusesWhenTheAskingParticipantIsNotTheRunResponder() {
        stubSurfaceReadable(true);
        UUID askingId = UUID.randomUUID();
        SessionParticipant participant = askingParticipant("99999999-9999-9999-9999-999999999999");
        when(participants.findByIdAndSessionId(askingId, UUID.fromString(SESSION_ID)))
                .thenReturn(Optional.of(participant));
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(childRunWithResponder()));

        CpApiException refused = assertThrows(CpApiException.class, () -> service.recordPending(
                SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID, PROMPT, null, askingId));

        assertEquals(HttpStatus.BAD_GATEWAY, refused.getStatus());
        assertEquals("AGENT_EVENT_ID_MISMATCH", refused.getCode());
        verify(questions, never()).save(any());
    }
}
