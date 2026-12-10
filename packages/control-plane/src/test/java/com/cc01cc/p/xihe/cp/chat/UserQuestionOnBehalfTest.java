package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
import com.cc01cc.p.xihe.cp.trigger.DecisionGuardGrant;
import com.cc01cc.p.xihe.cp.trigger.DecisionGuardGrantReader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Instant;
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
 * task-1913: the delegated ask-user answer path.
 *
 * <p>Only the question's own addressee can be represented, only with an explicit enabled grant,
 * and the durable audit records both the acting guard and {@code on_behalf_of_user_id}. A
 * stranger's question is the same uniform 404 as a missing row.</p>
 */
class UserQuestionOnBehalfTest {

    private static final String ANSWER = "run the reversible step";
    private static final UUID ADDRESSEE = UUID.randomUUID();
    private static final UUID GUARD = UUID.randomUUID();
    private static final UUID QUESTION_ID = UUID.randomUUID();
    private static final String WORKSPACE = UUID.randomUUID().toString();

    private final UserQuestionRepository questions = mock(UserQuestionRepository.class);
    private final ChatRunRepository runs = mock(ChatRunRepository.class);
    private final ChatApprovalRepository approvals = mock(ChatApprovalRepository.class);
    private final SessionRepository sessions = mock(SessionRepository.class);
    private final SessionReadAccess sessionReadAccess = mock(SessionReadAccess.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final UserQuestionAgentClient agentClient = mock(UserQuestionAgentClient.class);
    private final ChatRunDispatchQueueService dispatchQueue = mock(ChatRunDispatchQueueService.class);
    private final DecisionGuardGrantReader grants = mock(DecisionGuardGrantReader.class);

    private static final PlatformTransactionManager TX_MANAGER = new PlatformTransactionManager() {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
        }

        @Override
        public void rollback(TransactionStatus status) {
        }
    };

    private final UserQuestionService service = new UserQuestionService(questions, runs, approvals,
            sessions, agentClient, sessionReadAccess, audit, TX_MANAGER, dispatchQueue, null);

    @BeforeEach
    void wireGrantReader() {
        service.setDecisionGuardGrants(grants);
        when(dispatchQueue.resumeQuestionOrPark(any(), any())).thenReturn(true);
    }

    @Test
    void theGrantedGuardAnswersTheAddresseesQuestionAndAuditsOnBehalf() {
        UserQuestion row = pendingRow();
        when(questions.findById(QUESTION_ID)).thenReturn(Optional.of(row));
        when(questions.markAnswered(eq(QUESTION_ID), eq(ANSWER), any())).thenReturn(1);
        when(grants.grantFor(eq(GUARD),
                eq(com.cc01cc.p.xihe.cp.event.TriggerTypes.EventType.USER_QUESTION_ASKED),
                eq(UUID.fromString(WORKSPACE)), eq(ADDRESSEE)))
                .thenReturn(Optional.of(new DecisionGuardGrant(ADDRESSEE.toString(),
                        UUID.randomUUID().toString(), WORKSPACE)));

        UserQuestion answered = service.answerOnBehalf(QUESTION_ID, GUARD.toString(),
                ADDRESSEE.toString(), ANSWER, WORKSPACE);

        assertEquals(UserQuestion.STATE_ANSWERED, answered.getState());
        verify(audit).recordDurableChange(eq(GUARD.toString()), any(),
                eq("user_question_answered"), eq("user_question"), eq(QUESTION_ID.toString()),
                any(), eq(ADDRESSEE));
    }

    @Test
    void aGuardCannotAnswerForAnotherUserEvenWithItsOwnGrant() {
        UUID otherAddressee = UUID.randomUUID();
        UserQuestion row = pendingRow(otherAddressee);
        when(questions.findById(QUESTION_ID)).thenReturn(Optional.of(row));
        // The guard does hold a grant — but for ADDRESSEE, not for the row's addressee.
        when(grants.grantFor(any(), any(), any(), any())).thenReturn(Optional.of(
                new DecisionGuardGrant(ADDRESSEE.toString(), UUID.randomUUID().toString(),
                        WORKSPACE)));

        CpApiException refused = assertThrows(CpApiException.class, () ->
                service.answerOnBehalf(QUESTION_ID, GUARD.toString(), ADDRESSEE.toString(),
                        ANSWER, WORKSPACE));

        assertEquals(404, refused.getStatus().value());
        assertEquals("QUESTION_NOT_FOUND", refused.getCode());
        verify(questions, never()).markAnswered(any(), any(), any());
    }

    @Test
    void withoutAGrantTheOnBehalfPathIsTheSame404AsAMissingRow() {
        UserQuestion row = pendingRow();
        when(questions.findById(QUESTION_ID)).thenReturn(Optional.of(row));
        when(grants.grantFor(any(), any(), any(), any())).thenReturn(Optional.empty());

        CpApiException refused = assertThrows(CpApiException.class, () ->
                service.answerOnBehalf(QUESTION_ID, GUARD.toString(), ADDRESSEE.toString(),
                        ANSWER, WORKSPACE));

        assertEquals(404, refused.getStatus().value());
        assertEquals("QUESTION_NOT_FOUND", refused.getCode());
        verify(questions, never()).markAnswered(any(), any(), any());
    }

    @Test
    void theNormalAddresseeAnswerPathIsUnchanged() {
        UserQuestion row = pendingRow();
        when(questions.findById(QUESTION_ID)).thenReturn(Optional.of(row));
        when(questions.markAnswered(eq(QUESTION_ID), eq(ANSWER), any())).thenReturn(1);

        service.answer(QUESTION_ID, ADDRESSEE.toString(), ANSWER);

        verify(audit).recordDurableChange(eq(ADDRESSEE.toString()), any(),
                eq("user_question_answered"), eq("user_question"), eq(QUESTION_ID.toString()),
                any());
    }

    private static UserQuestion pendingRow() {
        return pendingRow(ADDRESSEE);
    }

    private static UserQuestion pendingRow(UUID addressee) {
        UserQuestion row = new UserQuestion(UUID.randomUUID(), UUID.randomUUID(), null, addressee,
                "approve the reversible step?", Instant.now().plusSeconds(60));
        setId(row, QUESTION_ID);
        return row;
    }

    /** The entity generates its id on persist; the mocked lane pins it. */
    private static void setId(UserQuestion row, UUID id) {
        try {
            java.lang.reflect.Field field = UserQuestion.class.getDeclaredField("id");
            field.setAccessible(true);
            field.set(row, id);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
