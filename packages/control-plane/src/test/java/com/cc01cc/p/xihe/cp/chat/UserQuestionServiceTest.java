package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserQuestionServiceTest {
    private static final String RUN_ID = "11111111-1111-1111-1111-111111111111";
    private static final String SESSION_ID = "55555555-5555-5555-5555-555555555555";
    private static final String USER_ID = "33333333-3333-3333-3333-333333333333";
    private static final String OTHER_USER_ID = "66666666-6666-6666-6666-666666666666";
    private static final String WORKSPACE_ID = "44444444-4444-4444-4444-444444444444";
    private static final String PARENT_RUN_ID = "77777777-7777-7777-7777-777777777777";
    private static final String PROMPT = "which branch should I rebase onto?";
    private static final String ANSWER = "rebase onto develop";
    private static final java.time.Instant PROJECTION_INSTANT =
            java.time.Instant.parse("2026-11-07T00:00:00Z");
    private final UserQuestionRepository questions = mock(UserQuestionRepository.class);
    private final ChatRunRepository runs = mock(ChatRunRepository.class);
    private final ChatApprovalRepository approvals = mock(ChatApprovalRepository.class);
    private final SessionRepository sessions = mock(SessionRepository.class);
    private final SessionReadAccess sessionReadAccess = mock(SessionReadAccess.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final UserQuestionAgentClient agentClient = mock(UserQuestionAgentClient.class);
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
    private final ChatRunDispatchQueueService dispatchQueue =
            org.mockito.Mockito.mock(ChatRunDispatchQueueService.class);
    @org.junit.jupiter.api.BeforeEach
    void stubImmediateResume() {
        org.mockito.Mockito.when(dispatchQueue.resumeQuestionOrPark(any(), any()))
                .thenAnswer(invocation -> {
                    UserQuestion row = invocation.getArgument(0);
                    String answer = invocation.getArgument(1);
                    agentClient.respond(row.getId().toString(), row.getSessionId().toString(),
                            row.getRunId().toString(), answer);
                    return true;
                });
    }
    private final UserQuestionService service = new UserQuestionService(questions, runs, approvals,
            sessions, agentClient, sessionReadAccess, audit, TX_MANAGER, dispatchQueue, null);
    @Test
    void answer_parksTheResumeWhenTheSessionHasNoExecutionSlot() {
        UserQuestion row = pendingRow();
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        when(questions.markAnswered(eq(row.getId()), eq(ANSWER), any())).thenReturn(1);
        org.mockito.Mockito.doReturn(false).when(dispatchQueue)
                .resumeQuestionOrPark(any(), any());
        service.answer(row.getId(), USER_ID, ANSWER);
        verify(agentClient, never()).respond(any(), any(), any(), any());
        verify(audit).recordDurableChange(eq(USER_ID), any(), eq("user_question_answered"),
                eq("user_question"), eq(row.getId().toString()), any());
    }
    @Test
    void answer_delegatesTheResumeDecisionToTheGate() {
        UserQuestion row = pendingRow();
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        when(questions.markAnswered(eq(row.getId()), eq(ANSWER), any())).thenReturn(1);
        service.answer(row.getId(), USER_ID, ANSWER);
        verify(dispatchQueue).resumeQuestionOrPark(eq(row), eq(ANSWER));
        verify(agentClient).respond(eq(row.getId().toString()), eq(SESSION_ID), eq(RUN_ID), eq(ANSWER));
    }
    @Test
    void recordPending_locksTheRunBeforeReadingTheTwoTables() {
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID))).thenReturn(Optional.of(rootRun()));
        when(approvals.findByRunIdAndStateIn(eq(RUN_ID), any())).thenReturn(List.of());
        when(questions.existsByRunIdAndState(UUID.fromString(RUN_ID), UserQuestion.STATE_PENDING))
                .thenReturn(false);
        when(questions.save(any(UserQuestion.class))).thenAnswer(call -> call.getArgument(0));
        UserQuestion saved = service.recordPending(SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID,
                "  " + PROMPT + "  ", Instant.now().plusSeconds(600), null);
        verify(runs).findByIdForUpdate(UUID.fromString(RUN_ID));
        verify(runs, never()).findById(any());
        assertEquals(UserQuestion.STATE_PENDING, saved.getState());
        assertEquals(PROMPT, saved.getPrompt(), "the writer trims the body before persisting it");
        assertEquals(UUID.fromString(USER_ID), saved.getAddresseeUserId(),
                "v1 addressee is the run owner (PLAN-0648 decision #14)");
        assertEquals(UUID.fromString(RUN_ID), saved.getRunId());
        assertEquals(UUID.fromString(SESSION_ID), saved.getSessionId());
    }
    @Test
    void recordPending_noLongerRefusesAChildRunForHavingAParentRun() {
        ChatRun child = rootRun();
        child.setParentRunId(PARENT_RUN_ID);
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID))).thenReturn(Optional.of(child));
        when(approvals.findByRunIdAndStateIn(eq(RUN_ID), any())).thenReturn(List.of());
        when(questions.existsByRunIdAndState(UUID.fromString(RUN_ID), UserQuestion.STATE_PENDING))
                .thenReturn(false);
        when(questions.save(any(UserQuestion.class))).thenAnswer(call -> call.getArgument(0));
        UserQuestion saved = service.recordPending(SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID,
                PROMPT, null, null);
        assertEquals(UserQuestion.STATE_PENDING, saved.getState());
        verify(questions).save(any(UserQuestion.class));
    }
    @Test
    void recordPending_refusesWhenAnApprovalStillOwnsTheHumanSlot() {
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID))).thenReturn(Optional.of(rootRun()));
        when(approvals.findByRunIdAndStateIn(eq(RUN_ID), any()))
                .thenReturn(List.of(mock(ChatApproval.class)));
        CpApiException conflict = assertThrows(CpApiException.class, () -> service.recordPending(
                SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID, PROMPT, null, null));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
        assertEquals("QUESTION_APPROVAL_PENDING", conflict.getCode());
        verify(questions, never()).save(any());
    }
    @Test
    void recordPending_refusesASecondPendingQuestionOfTheSameRun() {
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID))).thenReturn(Optional.of(rootRun()));
        when(approvals.findByRunIdAndStateIn(eq(RUN_ID), any())).thenReturn(List.of());
        when(questions.existsByRunIdAndState(UUID.fromString(RUN_ID), UserQuestion.STATE_PENDING))
                .thenReturn(true);
        CpApiException conflict = assertThrows(CpApiException.class, () -> service.recordPending(
                SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID, PROMPT, null, null));
        assertEquals("QUESTION_ALREADY_PENDING", conflict.getCode());
        verify(questions, never()).save(any());
    }
    @Test
    void recordPending_failsClosedOnBadInputsBeforeWritingAnything() {
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID))).thenReturn(Optional.empty());
        CpApiException unknownRun = assertThrows(CpApiException.class, () -> service.recordPending(
                SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID, PROMPT, null, null));
        assertEquals("AGENT_EVENT_ID_MISMATCH", unknownRun.getCode());
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID))).thenReturn(Optional.of(rootRun()));
        CpApiException blank = assertThrows(CpApiException.class, () -> service.recordPending(
                SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID, "   ", null, null));
        assertEquals("AGENT_EVENT_INVALID", blank.getCode());
        String tooLong = "x".repeat(UserQuestionService.MAX_PROMPT_LENGTH + 1);
        CpApiException oversize = assertThrows(CpApiException.class, () -> service.recordPending(
                SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID, tooLong, null, null));
        assertEquals("AGENT_EVENT_INVALID", oversize.getCode());
        CpApiException foreignUser = assertThrows(CpApiException.class, () -> service.recordPending(
                SESSION_ID, RUN_ID, OTHER_USER_ID, WORKSPACE_ID, PROMPT, null, null));
        assertEquals("AGENT_EVENT_ID_MISMATCH", foreignUser.getCode(),
                "the event must belong to the active run");
        verify(questions, never()).save(any());
    }
    @Test
    void answer_isAddresseeOnlyAndNeverLeaksExistence() {
        UserQuestion row = pendingRow();
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        CpApiException notYours = assertThrows(CpApiException.class,
                () -> service.answer(row.getId(), OTHER_USER_ID, ANSWER));
        assertEquals(HttpStatus.NOT_FOUND, notYours.getStatus(),
                "a non-addressee must see the same 404 as a nonexistent question");
        assertEquals("QUESTION_NOT_FOUND", notYours.getCode());
        verify(questions, never()).markAnswered(any(), anyString(), any());
    }
    @Test
    void answer_winsThePendingRowAndAuditsWithoutTheBody() {
        UserQuestion row = pendingRow();
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        when(questions.markAnswered(eq(row.getId()), eq(ANSWER), any())).thenReturn(1);
        UserQuestion answered = service.answer(row.getId(), USER_ID, ANSWER);
        assertEquals(UserQuestion.STATE_ANSWERED, answered.getState());
        assertEquals(ANSWER, answered.getAnswer());
        assertNotNull(answered.getSettledAt());
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).recordDurableChange(eq(USER_ID), isNull(), eq("user_question_answered"),
                eq("user_question"), eq(row.getId().toString()), detail.capture());
        assertFalse(detail.getValue().contains(ANSWER),
                "the answer body must never reach the audit stream: " + detail.getValue());
        assertTrue(detail.getValue().contains(row.getId().toString()));
        assertTrue(detail.getValue().contains("\"answerLength\":" + ANSWER.length()));
    }
    @Test
    void answer_reportsAlreadySettledWhenTheCasLosesToAnotherActor() {
        UserQuestion row = pendingRow();
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        when(questions.markAnswered(eq(row.getId()), anyString(), any())).thenReturn(0);
        when(questions.findStateById(row.getId())).thenReturn(Optional.of(UserQuestion.STATE_ANSWERED));
        CpApiException conflict = assertThrows(CpApiException.class,
                () -> service.answer(row.getId(), USER_ID, ANSWER));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
        assertEquals("QUESTION_ALREADY_SETTLED", conflict.getCode());
        verify(questions, never()).settlePending(any(), anyString(), any());
    }
    @Test
    void answer_reportsExpiredAndSettlesLazilyWhenTheDeadlineWon() {
        UserQuestion row = pendingRow();
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        when(questions.markAnswered(eq(row.getId()), anyString(), any())).thenReturn(0);
        when(questions.findStateById(row.getId())).thenReturn(Optional.of(UserQuestion.STATE_PENDING));
        CpApiException conflict = assertThrows(CpApiException.class,
                () -> service.answer(row.getId(), USER_ID, ANSWER));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
        assertEquals("QUESTION_EXPIRED", conflict.getCode());
        verify(questions).settlePending(eq(row.getId()), eq(UserQuestion.STATE_EXPIRED), any());
    }
    @Test
    void answer_reportsExpiredWhenAReadAlreadySettledTheOverdueRow() {
        UserQuestion row = pendingRow();
        row.setState(UserQuestion.STATE_EXPIRED);
        row.setExpiresAt(Instant.now().minusSeconds(1));
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        when(questions.markAnswered(eq(row.getId()), anyString(), any())).thenReturn(0);
        when(questions.findStateById(row.getId())).thenReturn(Optional.of(UserQuestion.STATE_EXPIRED));
        CpApiException conflict = assertThrows(CpApiException.class,
                () -> service.answer(row.getId(), USER_ID, ANSWER));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
        assertEquals("QUESTION_EXPIRED", conflict.getCode());
        verify(questions, never()).settlePending(any(), anyString(), any());
        verify(agentClient, never()).respond(any(), any(), any(), any());
    }
    @Test
    void answer_validatesTheBodyOnlyForTheAddressee() {
        UserQuestion row = pendingRow();
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        CpApiException blank = assertThrows(CpApiException.class,
                () -> service.answer(row.getId(), USER_ID, "  "));
        assertEquals(HttpStatus.BAD_REQUEST, blank.getStatus());
        assertEquals("INVALID_REQUEST", blank.getCode());
        verify(questions, never()).markAnswered(any(), anyString(), any());
        verify(agentClient, never()).respond(any(), any(), any(), any());
        CpApiException stranger = assertThrows(CpApiException.class,
                () -> service.answer(row.getId(), OTHER_USER_ID, "  "));
        assertEquals(HttpStatus.NOT_FOUND, stranger.getStatus());
        assertEquals("QUESTION_NOT_FOUND", stranger.getCode());
    }
    @Test
    void answer_deliversToTheAgentOnlyAfterTheCasWins() {
        UserQuestion row = pendingRow();
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        when(questions.markAnswered(eq(row.getId()), eq(ANSWER), any())).thenReturn(1);
        service.answer(row.getId(), USER_ID, ANSWER);
        ArgumentCaptor<String> delivered = ArgumentCaptor.forClass(String.class);
        verify(agentClient).respond(eq(row.getId().toString()), eq(SESSION_ID), eq(RUN_ID),
                delivered.capture());
        assertEquals(ANSWER, delivered.getValue(),
                "the internal call carries the body — that is its whole purpose");
    }
    @Test
    void answer_doesNotCallTheAgentWhenTheCasLost() {
        UserQuestion row = pendingRow();
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        when(questions.markAnswered(eq(row.getId()), anyString(), any())).thenReturn(0);
        when(questions.findStateById(row.getId())).thenReturn(Optional.of(UserQuestion.STATE_ANSWERED));
        assertThrows(CpApiException.class, () -> service.answer(row.getId(), USER_ID, ANSWER));
        verify(agentClient, never()).respond(any(), any(), any(), any());
    }
    @Test
    void answer_surfacesADeliveryFailureAndWritesNoAudit() {
        UserQuestion row = pendingRow();
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        when(questions.markAnswered(eq(row.getId()), eq(ANSWER), any())).thenReturn(1);
        org.mockito.Mockito.doThrow(new CpApiException(HttpStatus.BAD_GATEWAY,
                        "AGENT_QUESTION_DELIVERY_FAILED", "Agent did not accept the answer (status 500)"))
                .when(agentClient).respond(any(), any(), any(), any());
        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.answer(row.getId(), USER_ID, ANSWER));
        assertEquals("AGENT_QUESTION_DELIVERY_FAILED", failure.getCode());
        assertEquals(HttpStatus.BAD_GATEWAY, failure.getStatus());
        verify(audit, never()).recordDurableChange(any(), any(), any(), any(), any(), any());
    }
    @Test
    void settle_onlyAcceptsTheTwoTerminalTargetsAndIsIdempotent() {
        UUID id = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class,
                () -> service.settle(id, UserQuestion.STATE_ANSWERED),
                "answered is reachable only through answer()");
        assertThrows(IllegalArgumentException.class, () -> service.settle(id, "nonsense"));
        when(questions.settlePending(eq(id), eq(UserQuestion.STATE_EXPIRED), any())).thenReturn(0);
        assertEquals(0, service.settle(id, UserQuestion.STATE_EXPIRED),
                "nothing pending means nothing to do — a repeat must not fail the caller");
    }
    @Test
    void cancelPendingForTerminalRun_mapsCancelledRunsToCancelledAndTheRestToExpired() {
        UUID runId = UUID.fromString(RUN_ID);
        when(questions.settlePendingForRun(eq(runId), eq(UserQuestion.STATE_CANCELLED), any()))
                .thenReturn(2);
        when(questions.settlePendingForRun(eq(runId), eq(UserQuestion.STATE_EXPIRED), any()))
                .thenReturn(1);
        assertEquals(2, service.cancelPendingForTerminalRun(runId, "cancelled"));
        assertEquals(1, service.cancelPendingForTerminalRun(runId, "succeeded"));
        assertEquals(0, service.cancelPendingForTerminalRun(null, "failed"));
        verify(questions, never()).settlePending(any(), anyString(), any());
    }
    @Test
    void logsCarryTheQuestionIdAndLengthButNeverTheBody() {
        when(runs.findByIdForUpdate(UUID.fromString(RUN_ID))).thenReturn(Optional.of(rootRun()));
        when(approvals.findByRunIdAndStateIn(eq(RUN_ID), any())).thenReturn(List.of());
        when(questions.existsByRunIdAndState(UUID.fromString(RUN_ID), UserQuestion.STATE_PENDING))
                .thenReturn(false);
        when(questions.save(any(UserQuestion.class))).thenAnswer(call -> {
            UserQuestion row = call.getArgument(0);
            row.setId(UUID.randomUUID());
            return row;
        });
        UserQuestion saved = service.recordPending(SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID, PROMPT,
                null, null);
        UserQuestion answered = pendingRow(saved.getId());
        when(questions.findById(saved.getId())).thenReturn(Optional.of(answered));
        when(questions.markAnswered(eq(saved.getId()), eq(ANSWER), any())).thenReturn(1);
        org.slf4j.Logger serviceLogger = org.slf4j.LoggerFactory.getLogger(UserQuestionService.class);
        ch.qos.logback.classic.Logger logbackLogger = (ch.qos.logback.classic.Logger) serviceLogger;
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logbackLogger.addAppender(appender);
        try {
            service.recordPending(SESSION_ID, RUN_ID, USER_ID, WORKSPACE_ID, PROMPT, null, null);
            service.answer(saved.getId(), USER_ID, ANSWER);
        } finally {
            logbackLogger.detachAppender(appender);
        }
        List<String> messages = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .toList();
        assertTrue(messages.stream().anyMatch(message -> message.contains("run_question_asked")),
                "the creation is observable: " + messages);
        assertTrue(messages.stream().anyMatch(message -> message.contains("run_question_answered")),
                "the answer is observable: " + messages);
        assertTrue(messages.stream().anyMatch(message -> message.contains("promptLength=")),
                "the prompt is observable only as a length: " + messages);
        for (String message : messages) {
            assertFalse(message.contains(PROMPT), "question body leaked into a log line: " + message);
            assertFalse(message.contains(ANSWER), "answer body leaked into a log line: " + message);
        }
    }
    private ChatRun rootRun() {
        return new ChatRun(RUN_ID, SESSION_ID, USER_ID, WORKSPACE_ID, "idem-" + UUID.randomUUID(),
                "hash", "openai", "gpt-test", "workspace", "streaming");
    }
    private UserQuestion pendingRow() {
        return pendingRow(UUID.randomUUID());
    }
    private UserQuestion pendingRow(UUID id) {
        UserQuestion row = new UserQuestion(UUID.fromString(SESSION_ID), UUID.fromString(RUN_ID), null,
                UUID.fromString(USER_ID), PROMPT, null);
        row.setId(id);
        return row;
    }
    @Test
    void findProjection_boundsTheWindowAndDefaultsToPending() {
        when(questions.findByAddresseeUserIdAndStateOrderByCreatedAtDesc(
                eq(UUID.fromString(USER_ID)), eq(UserQuestion.STATE_PENDING), any(Pageable.class)))
                .thenReturn(List.of(pendingRow()));
        assertEquals(1, service.findProjection(USER_ID, null, 0).size());
        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(questions).findByAddresseeUserIdAndStateOrderByCreatedAtDesc(
                eq(UUID.fromString(USER_ID)), eq(UserQuestion.STATE_PENDING), page.capture());
        assertEquals(20, page.getValue().getPageSize(), "an unbounded limit is capped to the default");
        assertEquals(0, page.getValue().getPageNumber());
        assertThrows(CpApiException.class, () -> service.findProjection(USER_ID, "dispatching", 10));
    }
    @Test
    void inboxReadsSettleOverdueRowsBeforeProjectingAndCounting() {
        UUID addressee = UUID.fromString(USER_ID);
        when(questions.settleExpiredForAddressee(eq(addressee), any())).thenReturn(1);
        service.findProjection(USER_ID, null, 10);
        service.pendingCount(USER_ID);
        verify(questions, org.mockito.Mockito.times(2))
                .settleExpiredForAddressee(eq(addressee), any());
    }
    @Test
    void singleReadSettlesTheOverdueRowBeforeReturningIt() {
        UserQuestion row = pendingRow();
        when(questions.findById(row.getId())).thenReturn(Optional.of(row));
        UserQuestion read = service.findReadable(row.getId(), USER_ID);
        assertEquals(row.getId(), read.getId());
        verify(questions).settleExpiredById(eq(row.getId()), any());
    }
    @Test
    void findProjectionWithCount_readsTheClockExactlyOnce() {
        CountingClock clock = new CountingClock(PROJECTION_INSTANT);
        stubInboxReads();
        UserQuestionService.ProjectionSnapshot snapshot =
                serviceAt(clock).findProjectionWithCount(USER_ID, null, 10);
        assertEquals(1, snapshot.items().size());
        assertEquals(1L, snapshot.pendingCount());
        assertEquals(1, clock.reads.get(),
                "a second clock read is the BL-423 defect: the deadline can fall between the two");
    }
    @Test
    void findProjectionWithCount_settlesOnceBeforeProjectingAndCounting() {
        UUID addressee = UUID.fromString(USER_ID);
        when(questions.settleExpiredForAddressee(eq(addressee), any())).thenReturn(0);
        stubInboxReads();
        serviceAt(new CountingClock(PROJECTION_INSTANT)).findProjectionWithCount(USER_ID, null, 10);
        verify(questions, org.mockito.Mockito.times(1))
                .settleExpiredForAddressee(eq(addressee), any());
    }
    @Test
    void findProjectionWithCount_logsNothingWhenTheInboxIsEmpty() {
        when(questions.findByAddresseeUserIdAndStateOrderByCreatedAtDesc(
                eq(UUID.fromString(USER_ID)), eq(UserQuestion.STATE_PENDING), any(Pageable.class)))
                .thenReturn(List.of());
        when(questions.countByAddresseeUserIdAndState(eq(UUID.fromString(USER_ID)),
                eq(UserQuestion.STATE_PENDING))).thenReturn(0L);
        ch.qos.logback.classic.Logger serviceLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(UserQuestionService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        serviceLogger.addAppender(appender);
        UserQuestionService.ProjectionSnapshot snapshot;
        try {
            snapshot = serviceAt(new CountingClock(PROJECTION_INSTANT))
                    .findProjectionWithCount(USER_ID, null, 10);
        } finally {
            serviceLogger.detachAppender(appender);
            appender.stop();
        }
        assertTrue(snapshot.items().isEmpty(), "an empty inbox yields an empty page");
        assertEquals(0L, snapshot.pendingCount(), "and a zero badge");
        List<String> messages = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .toList();
        assertTrue(messages.isEmpty(), "an empty inbox must not log anything, got: " + messages);
    }
    @Test
    void findProjectionWithCount_cannotStraddleTheDeadlineBecauseThereIsOnlyOneInstant() {
        TickClock clock = new TickClock(PROJECTION_INSTANT, java.time.Duration.ofSeconds(30));
        when(questions.findByAddresseeUserIdAndStateOrderByCreatedAtDesc(
                eq(UUID.fromString(USER_ID)), eq(UserQuestion.STATE_PENDING), any(Pageable.class)))
                .thenReturn(List.of(pendingRow()));
        when(questions.countByAddresseeUserIdAndState(eq(UUID.fromString(USER_ID)),
                eq(UserQuestion.STATE_PENDING))).thenReturn(1L);
        UserQuestionService.ProjectionSnapshot snapshot =
                serviceAt(clock).findProjectionWithCount(USER_ID, null, 10);
        assertEquals(1, snapshot.items().size());
        assertEquals(snapshot.items().size(), snapshot.pendingCount(),
                "the list and the badge come from one instant, so they can never disagree");
        assertEquals(1, clock.reads.get());
    }
    private void stubInboxReads() {
        when(questions.findByAddresseeUserIdAndStateOrderByCreatedAtDesc(
                eq(UUID.fromString(USER_ID)), eq(UserQuestion.STATE_PENDING), any(Pageable.class)))
                .thenReturn(List.of(pendingRow()));
        when(questions.countByAddresseeUserIdAndState(eq(UUID.fromString(USER_ID)),
                eq(UserQuestion.STATE_PENDING))).thenReturn(1L);
    }
    private UserQuestionService serviceAt(java.time.Clock clock) {
        return new UserQuestionService(questions, runs, approvals, sessions, agentClient,
                sessionReadAccess, audit, TX_MANAGER, clock, dispatchQueue, null);
    }
    private static final class CountingClock extends java.time.Clock {
        private final java.time.Instant fixed;
        private final java.util.concurrent.atomic.AtomicInteger reads =
                new java.util.concurrent.atomic.AtomicInteger();
        private CountingClock(java.time.Instant fixed) {
            this.fixed = fixed;
        }
        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }
        @Override
        public java.time.Clock withZone(java.time.ZoneId zone) {
            return this;
        }
        @Override
        public java.time.Instant instant() {
            reads.incrementAndGet();
            return fixed;
        }
    }
    private UserQuestion runQuestion(String state, Instant expiresAt, String answer) {
        UserQuestion row = new UserQuestion(UUID.fromString(SESSION_ID), UUID.fromString(RUN_ID),
                null, UUID.fromString(USER_ID), PROMPT, expiresAt);
        row.setId(UUID.randomUUID());
        row.setState(state);
        row.setAnswer(answer);
        return row;
    }
    @Test
    void agentWaitingRowReturnsEmptyWhenThereIsNoRowOrBadRunId() {
        when(questions.findFirstByRunIdOrderByCreatedAtDescIdDesc(any())).thenReturn(Optional.empty());
        assertTrue(service.agentWaitingRow(RUN_ID).isEmpty());
        assertTrue(service.agentWaitingRow("not-a-uuid").isEmpty());
        verify(questions, never()).settleExpiredById(any(), any());
    }
    @Test
    void agentWaitingRowReturnsPendingForTheAgentToRearm() {
        when(questions.findFirstByRunIdOrderByCreatedAtDescIdDesc(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runQuestion(UserQuestion.STATE_PENDING,
                        Instant.now().plusSeconds(300), null)));
        Optional<UserQuestionService.AgentWaitingView> view = service.agentWaitingRow(RUN_ID);
        assertTrue(view.isPresent());
        assertEquals(UserQuestion.STATE_PENDING, view.get().state());
        assertEquals(null, view.get().answer(), "pending ⇒ no answer envelope yet");
    }
    @Test
    void agentWaitingRowLazilySettlesAnOverduePendingToNoAnswer() {
        UserQuestion overdue = runQuestion(UserQuestion.STATE_PENDING,
                Instant.now().minusSeconds(1), null);
        when(questions.findFirstByRunIdOrderByCreatedAtDescIdDesc(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(overdue));
        assertTrue(service.agentWaitingRow(RUN_ID).isEmpty());
        verify(questions).settleExpiredById(eq(overdue.getId()), any());
    }
    @Test
    void agentWaitingRowReturnsTheDurableAnswerEnvelope() {
        when(questions.findFirstByRunIdOrderByCreatedAtDescIdDesc(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runQuestion(UserQuestion.STATE_ANSWERED, null, ANSWER)));
        Optional<UserQuestionService.AgentWaitingView> view = service.agentWaitingRow(RUN_ID);
        assertTrue(view.isPresent());
        assertEquals(UserQuestion.STATE_ANSWERED, view.get().state());
        assertEquals(ANSWER, view.get().answer());
    }
    @Test
    void agentWaitingRowNeverExposesTerminalOrPrompt() {
        when(questions.findFirstByRunIdOrderByCreatedAtDescIdDesc(UUID.fromString(RUN_ID)))
                .thenReturn(Optional.of(runQuestion(UserQuestion.STATE_CANCELLED, null, null)));
        assertTrue(service.agentWaitingRow(RUN_ID).isEmpty());
        assertEquals(4, UserQuestionService.AgentWaitingView.class.getRecordComponents().length,
                "信封只有 questionId/state/answer/expiresAt —— prompt 永不出 CP（spec §5.2）");
    }
    private static final class TickClock extends java.time.Clock {
        private final java.time.Instant start;
        private final java.time.Duration step;
        private final java.util.concurrent.atomic.AtomicInteger reads =
                new java.util.concurrent.atomic.AtomicInteger();
        private TickClock(java.time.Instant start, java.time.Duration step) {
            this.start = start;
            this.step = step;
        }
        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }
        @Override
        public java.time.Clock withZone(java.time.ZoneId zone) {
            return this;
        }
        @Override
        public java.time.Instant instant() {
            return start.plus(step.multipliedBy(reads.getAndIncrement()));
        }
    }
}
