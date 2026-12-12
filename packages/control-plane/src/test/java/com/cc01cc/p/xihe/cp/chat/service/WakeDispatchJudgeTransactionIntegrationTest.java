package com.cc01cc.p.xihe.cp.chat.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.JudgeDecision;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.JudgeDecisionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WakeDispatchJudgeTransactionIntegrationTest extends AbstractH2Test {
    @Autowired
    private WakeDispatchService wakeDispatchService;
    @Autowired
    private SessionRepository sessions;
    @Autowired
    private SessionParticipantRepository participants;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @MockitoBean
    private SessionParticipantService participantService;
    @MockitoBean
    private JudgeModelClient judgeModelClient;
    @MockitoSpyBean
    private JudgeDecisionRepository judgeDecisionRepository;
    @Autowired
    private UserQuestionRepository userQuestions;
    @Autowired
    private UserRepository users;
    @Autowired
    private WorkspaceRepository workspaces;
    @Autowired
    private ChatRunRepository chatRuns;
    private UUID seedJudgeParticipant() {
        Session session = new Session();
        session.setId(UUID.randomUUID());
        session.setWorkspaceId(UUID.randomUUID().toString());
        session.setUserId(UUID.randomUUID().toString());
        session.setTitle("T2.1 judge transaction repro");
        sessions.saveAndFlush(session);
        SessionParticipant judge = new SessionParticipant(session.getId(),
                SessionParticipant.KIND_AGENT, UUID.randomUUID(), SessionParticipant.ROLE_MEMBER,
                20, SessionParticipant.WAKE_MENTION, SessionParticipant.RESPOND_JUDGE);
        judge.setId(UUID.randomUUID());
        return participants.saveAndFlush(judge).getId();
    }
    @Test
    void judgeAuditInsertFailureKeepsTheWakeRoundAndPersistsJudgedNo() throws JudgeModelClient.JudgeException {
        UUID participantId = seedJudgeParticipant();
        UUID sessionId = participants.findById(participantId).orElseThrow().getSessionId();
        stubJudgePath();
        doThrow(new DataIntegrityViolationException("judge_decisions insert failed"))
                .when(judgeDecisionRepository).save(any(JudgeDecision.class));
        ListAppender<ILoggingEvent> appender = attachWakeLog();
        try {
            AtomicReference<WakeDispatchService.WakeFireResult> fireResult = new AtomicReference<>();
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            assertDoesNotThrow(() -> template.executeWithoutResult(status -> fireResult.set(
                            wakeDispatchService.fire(participantId, "mention",
                                    "wake:mention:t2.1", sessionId, null))),
                    "the outer wake transaction must commit when only the judge insert failed");
            assertNotNull(fireResult.get(), "fire() must return a result");
            assertEquals("judged_no", fireResult.get().outcome());
            assertFalse(fireResult.get().dispatched());
            assertEquals(1, contextEventCount(sessionId, "wake_dispatch"),
                    "the judged_no wake_dispatch row must be durable after the outer commit");
            assertTrue(wakeDispatchPayload(sessionId).replaceAll("\\s+", "")
                            .contains("\"outcome\":\"judged_no\""),
                    "the durable wake_dispatch row must carry outcome=judged_no");
            assertEquals(0, judgeDecisionCount(sessionId),
                    "the mocked judge insert failed, so no judge row can exist");
            assertEquals(1, failureLogCount(appender, "DataIntegrityViolationException"),
                    "the ordinary judge write failure is logged once with its original type");
        } finally {
            detachWakeLog(appender);
        }
        verify(participantService, times(1))
                .judgeSpeakAs(anyString(), anyString(), anyString(), anyString());
        verify(judgeModelClient, times(1)).decide(any());
        verify(judgeDecisionRepository, times(1)).save(any(JudgeDecision.class));
    }
    @Test
    void unexpectedRollbackFromJudgeTransactionIsRethrownNotSwallowed() throws JudgeModelClient.JudgeException {
        UUID participantId = seedJudgeParticipant();
        UUID sessionId = participants.findById(participantId).orElseThrow().getSessionId();
        stubJudgePath();
        doThrow(new UnexpectedRollbackException("judge transaction commit failed"))
                .when(judgeDecisionRepository).save(any(JudgeDecision.class));
        ListAppender<ILoggingEvent> appender = attachWakeLog();
        try {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            UnexpectedRollbackException propagated = assertThrows(UnexpectedRollbackException.class,
                    () -> template.executeWithoutResult(status -> wakeDispatchService.fire(
                            participantId, "mention", "wake:mention:t2.1-rb", sessionId, null)));
            assertEquals("judge transaction commit failed", propagated.getMessage(),
                    "judgeSaysSpeak must rethrow the original UnexpectedRollbackException");
            assertEquals(0, contextEventCount(sessionId, "wake_dispatch"),
                    "the outer wake transaction must roll back when the judge transaction is broken");
            assertEquals(0, judgeDecisionCount(sessionId));
            assertEquals(1, failureLogCount(appender, "UnexpectedRollbackException"),
                    "the broken judge transaction is logged once before it is rethrown");
        } finally {
            detachWakeLog(appender);
        }
        verify(participantService, times(1))
                .judgeSpeakAs(anyString(), anyString(), anyString(), anyString());
        verify(judgeModelClient, times(1)).decide(any());
        verify(judgeDecisionRepository, times(1)).save(any(JudgeDecision.class));
    }
    @Test
    void judgeDecisionWritesNoUserQuestionsNorRespondPolicy() throws JudgeModelClient.JudgeException {
        JudgeZeroSideEffects fixture = seedJudgeZeroSideEffects();
        Map<String, String> policiesBefore = respondPolicySnapshot(fixture.sessionId());
        assertEquals(Set.of(SessionParticipant.RESPOND_ALWAYS,
                        SessionParticipant.RESPOND_WHEN_MENTIONED,
                        SessionParticipant.RESPOND_JUDGE,
                        SessionParticipant.RESPOND_MUTED),
                new HashSet<>(policiesBefore.values()),
                "the snapshot must contain all four respond_policy values");
        Map<String, Long> questionStatesBefore = userQuestionStateCounts(fixture.sessionId());
        assertEquals(Map.of(UserQuestion.STATE_PENDING, 1L), questionStatesBefore,
                "the fixture must start with exactly one pending question");
        long judgeDecisionsBefore = judgeDecisionCount(fixture.sessionId());
        long chatRunsBefore = rowCount("chat_runs");
        long auditLogsBefore = rowCount("audit_logs");
        long wakeDispatchBefore = contextEventCount(fixture.sessionId(), "wake_dispatch");
        when(participantService.judgeSpeakAs(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(SessionParticipantService.SpeakDecision.permit());
        stubJudgeVerdict("{\"speak\":false}");
        WakeDispatchService.WakeFireResult result = wakeDispatchService.fire(
                fixture.judgeParticipantId(), "mention", "wake:mention:t1.2",
                fixture.sessionId(), null);
        assertEquals("judged_no", result.outcome(), "speak=false must not dispatch a run");
        assertFalse(result.dispatched());
        assertNull(result.runId(), "a judged_no wake has no run");
        assertEquals(judgeDecisionsBefore + 1, judgeDecisionCount(fixture.sessionId()),
                "exactly one judge_decisions row must be added");
        Map<String, Object> decision = jdbc.queryForMap(
                "SELECT input_window, run_id, outcome FROM judge_decisions WHERE session_id = ?",
                fixture.sessionId());
        String inputWindow = (String) decision.get("input_window");
        assertNotNull(inputWindow, "judge_decisions.input_window must be populated");
        assertEquals(JudgeInputAssembler.EMPTY_WINDOW, inputWindow,
                "CP-2 (T1.2b): the window is assembled session history, not the inline trigger=… round=… string");
        assertNull(decision.get("run_id"), "a judged_no wake has no run row");
        assertEquals("succeeded", decision.get("outcome"));
        assertEquals(policiesBefore, respondPolicySnapshot(fixture.sessionId()),
                "judging must not rewrite any respond_policy value");
        assertEquals(questionStatesBefore, userQuestionStateCounts(fixture.sessionId()),
                "the pending question must stay pending");
        assertEquals(UserQuestion.STATE_PENDING, scalarString(
                "SELECT state FROM user_questions WHERE id = ?", fixture.questionId()));
        assertNull(scalarString("SELECT answer FROM user_questions WHERE id = ?",
                fixture.questionId()), "judging must not answer the question");
        assertEquals(chatRunsBefore, rowCount("chat_runs"),
                "a judged_no wake must not create a chat run");
        assertEquals(wakeDispatchBefore + 1, contextEventCount(fixture.sessionId(), "wake_dispatch"),
                "the fire path's wake_dispatch row is the only new durable audit");
        assertTrue(wakeDispatchPayload(fixture.sessionId()).replaceAll("\\s+", "")
                        .contains("\"outcome\":\"judged_no\""),
                "the wake_dispatch row must carry outcome=judged_no");
        assertEquals(auditLogsBefore, rowCount("audit_logs"),
                "JUDGE classes must not write audit_logs");
        verify(participantService, times(1))
                .judgeSpeakAs(anyString(), anyString(), anyString(), anyString());
        verify(judgeModelClient, times(1)).decide(any());
        verify(judgeDecisionRepository, times(1)).save(any(JudgeDecision.class));
    }
    private record JudgeZeroSideEffects(UUID judgeParticipantId, UUID sessionId, UUID questionId) {}
    private JudgeZeroSideEffects seedJudgeZeroSideEffects() {
        User addressee = users.saveAndFlush(new User(
                "plan-0690-t12-" + UUID.randomUUID() + "@test.local", "hash", "T1.2 addressee"));
        Workspace workspace = workspaces.saveAndFlush(
                new Workspace("plan-0690 T1.2 judge zero side effects"));
        Session session = new Session();
        session.setId(UUID.randomUUID());
        session.setWorkspaceId(workspace.getId().toString());
        session.setUserId(addressee.getId().toString());
        session.setTitle("T1.2 judge zero side effects");
        sessions.saveAndFlush(session);
        ChatRun run = chatRuns.saveAndFlush(new ChatRun(UUID.randomUUID().toString(),
                session.getId().toString(), addressee.getId().toString(),
                workspace.getId().toString(), "plan-0690-t12-" + UUID.randomUUID(),
                "a".repeat(64), "provider", "model", "workspace", "running"));
        String[] policies = {SessionParticipant.RESPOND_ALWAYS,
                SessionParticipant.RESPOND_WHEN_MENTIONED, SessionParticipant.RESPOND_JUDGE,
                SessionParticipant.RESPOND_MUTED};
        UUID judgeParticipantId = null;
        for (int index = 0; index < policies.length; index++) {
            SessionParticipant participant = new SessionParticipant(session.getId(),
                    SessionParticipant.KIND_AGENT, UUID.randomUUID(),
                    SessionParticipant.ROLE_MEMBER, 10 + index, SessionParticipant.WAKE_MENTION,
                    policies[index]);
            participant.setId(UUID.randomUUID());
            participants.saveAndFlush(participant);
            if (SessionParticipant.RESPOND_JUDGE.equals(policies[index])) {
                judgeParticipantId = participant.getId();
            }
        }
        assertNotNull(judgeParticipantId, "the JUDGE participant must be seeded");
        UserQuestion question = new UserQuestion(session.getId(), run.getId(), judgeParticipantId,
                addressee.getId(), "T1.2 pending question that must stay untouched", null);
        question.setId(UUID.randomUUID());
        UUID questionId = userQuestions.saveAndFlush(question).getId();
        return new JudgeZeroSideEffects(judgeParticipantId, session.getId(), questionId);
    }
    private Map<String, String> respondPolicySnapshot(UUID sessionId) {
        Map<String, String> snapshot = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT id, respond_policy FROM session_participants WHERE session_id = ? "
                        + "ORDER BY id",
                sessionId)) {
            snapshot.put(String.valueOf(row.get("id")), (String) row.get("respond_policy"));
        }
        return snapshot;
    }
    private Map<String, Long> userQuestionStateCounts(UUID sessionId) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT state, count(*) AS n FROM user_questions WHERE session_id = ? "
                        + "GROUP BY state ORDER BY state",
                sessionId)) {
            counts.put((String) row.get("state"), ((Number) row.get("n")).longValue());
        }
        return counts;
    }
    private long rowCount(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }
    private String scalarString(String sql, Object argument) {
        return jdbc.queryForObject(sql, String.class, argument);
    }
    private void stubJudgePath() throws JudgeModelClient.JudgeException {
        when(participantService.judgeSpeakAs(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(SessionParticipantService.SpeakDecision.permit());
        stubJudgeVerdict("{\"speak\":true}");
    }
    private void stubJudgeVerdict(String verdictJson) throws JudgeModelClient.JudgeException {
        when(judgeModelClient.decide(any()))
                .thenReturn(new JudgeModelClient.JudgeVerdict(verdictJson, 10L, 5L, 12L));
    }
    private ListAppender<ILoggingEvent> attachWakeLog() {
        Logger logger = (Logger) LoggerFactory.getLogger(WakeDispatchService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }
    private void detachWakeLog(ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(WakeDispatchService.class)).detachAppender(appender);
    }
    private long failureLogCount(ListAppender<ILoggingEvent> appender, String failureType) {
        return appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("event=wake_judge_failed"))
                .filter(message -> message.contains("failureType=" + failureType))
                .count();
    }
    private String wakeDispatchPayload(UUID sessionId) {
        String payload = jdbc.queryForObject(
                "SELECT payload::text FROM context_events "
                        + "WHERE session_id = ? AND event_type = 'wake_dispatch'",
                String.class, sessionId.toString());
        assertNotNull(payload, "the durable wake_dispatch row must exist");
        return payload;
    }
    private long contextEventCount(UUID sessionId, String eventType) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM context_events WHERE session_id = ? AND event_type = ?",
                Long.class, sessionId.toString(), eventType);
    }
    private long judgeDecisionCount(UUID sessionId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM judge_decisions WHERE session_id = ?",
                Long.class, sessionId);
    }
}
