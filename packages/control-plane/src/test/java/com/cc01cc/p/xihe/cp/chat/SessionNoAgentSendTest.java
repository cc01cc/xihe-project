package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.submit.SubmissionAdmission;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionResponderResolver;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-1365（用户裁定 2026-11-27）：没有智能体的会话也能发消息；不存在「主智能体」，
 * 只有默认 TO（可多选）。
 *
 * <p>本类钉两件事：① 会话没有快照/绑定身份时 {@code SubmissionAdmission} 不再抛 403；
 * ② {@code respondersFor} 按 respond_policy 求值，能返回 0 个、1 个或多个 TO。</p>
 *
 * <p>只新增本文件：{@code McpProxyTest}/{@code SessionParticipantServiceTest} 等既有测试不动
 * （task-1267 分区）。</p>
 */
class SessionNoAgentSendTest {

    private static final String USER_ID = "11111111-1111-1111-1111-111111111111";
    private static final String WS_ID = "22222222-2222-2222-2222-222222222222";

    @Test
    @DisplayName("反证①-pre：会话没有任何 agent 身份（快照 null / 无绑定）时，准入不再抛 403")
    void admissionNoLongerRejectsSessionWithoutAgentIdentity() {
        SessionRepository sessionRepository = mock(SessionRepository.class);
        ChatRunRepository chatRunRepository = mock(ChatRunRepository.class);
        EntityManager entityManager = mock(EntityManager.class);
        DbLockTimeout dbLockTimeout = mock(DbLockTimeout.class);
        SessionRunConcurrencyGate gate = mock(SessionRunConcurrencyGate.class);
        SubmissionAdmission admission = new SubmissionAdmission(
                sessionRepository, chatRunRepository, entityManager, dbLockTimeout, gate);

        UUID sessionUuid = UUID.randomUUID();
        Session session = mock(Session.class);
        when(session.getUserId()).thenReturn(USER_ID);
        when(session.getWorkspaceId()).thenReturn(WS_ID);
        when(session.isArchived()).thenReturn(false);
        when(session.getDeleteRequestedAt()).thenReturn(null);
        when(sessionRepository.findByIdForUpdate(sessionUuid)).thenReturn(Optional.of(session));

        Session admitted = admission.bindOrValidateAgentSession(sessionUuid.toString(), USER_ID, WS_ID);
        assertNotNull(admitted, "无 agent 身份的会话必须能通过准入（旧实现抛 AGENT_PRINCIPAL_MISSING 403）");
    }

    @Test
    @DisplayName("反证②：ALWAYS + WHEN_MENTIONED 两个 TO —— 不 @ 只有 ALWAYS，@ 到之后两个都响应")
    void respondersFollowRespondPolicy() {
        UUID sessionId = UUID.randomUUID();
        UUID alwaysPrincipal = UUID.randomUUID();
        UUID mentionedPrincipal = UUID.randomUUID();
        SessionParticipantRepository repository = mock(SessionParticipantRepository.class);
        // 先建好 mock 再 stub：在 when(...) 的参数里现造 mock 会触发 UnfinishedStubbing。
        List<SessionParticipant> roster = List.of(
                participant(alwaysPrincipal, SessionParticipant.RESPOND_ALWAYS),
                participant(mentionedPrincipal, SessionParticipant.RESPOND_WHEN_MENTIONED),
                participant(UUID.randomUUID(), SessionParticipant.RESPOND_MUTED));
        when(repository.findBySessionIdOrderByOrderIndexAsc(sessionId)).thenReturn(roster);

        SessionResponderResolver service = newService(repository);

        var withoutMention = service.respondersFor(sessionId, null, List.of());
        assertEquals(1, withoutMention.size(), "不 @ 时只应有 ALWAYS 那一个响应");
        assertEquals(alwaysPrincipal, withoutMention.get(0).principalId());

        var withMention = service.respondersFor(sessionId, null, List.of(mentionedPrincipal));
        assertEquals(2, withMention.size(), "@ 到 WHEN_MENTIONED 后，两个 TO 都响应");
        assertTrue(withMention.stream().anyMatch(r -> r.principalId().equals(mentionedPrincipal)));
    }

    @Test
    @DisplayName("守卫默认 MUTED 不进回答者；显式改为 WHEN_MENTIONED 后被 @ 才进入")
    void aMutedGuardIsNotAResponderUntilTheUserOptsItIn() {
        UUID sessionId = UUID.randomUUID();
        UUID guardPrincipal = UUID.randomUUID();
        SessionParticipant guard = participant(guardPrincipal, SessionParticipant.RESPOND_MUTED);
        when(guard.getRole()).thenReturn(SessionParticipant.ROLE_GUARD);
        SessionParticipantRepository repository = mock(SessionParticipantRepository.class);
        when(repository.findBySessionIdOrderByOrderIndexAsc(sessionId)).thenReturn(List.of(guard));

        SessionResponderResolver service = newService(repository);
        assertTrue(service.respondersFor(sessionId, null, List.of(guardPrincipal)).isEmpty(),
                "task-2181: the default guard membership never answers, even when mentioned");

        when(guard.getRespondPolicy()).thenReturn(SessionParticipant.RESPOND_WHEN_MENTIONED);
        assertTrue(service.respondersFor(sessionId, null, List.of()).isEmpty(),
                "WHEN_MENTIONED without a mention stays out");
        assertEquals(1, service.respondersFor(sessionId, null, List.of(guardPrincipal)).size(),
                "the explicit member-level opt-in makes @Guard hit the responder set");
    }

    @Test
    @DisplayName("无 TO：responders 为空列表（调用方据此只落消息、不派发 run）")
    void noRespondersMeansMessageOnly() {
        UUID sessionId = UUID.randomUUID();
        SessionParticipantRepository repository = mock(SessionParticipantRepository.class);
        when(repository.findBySessionIdOrderByOrderIndexAsc(sessionId)).thenReturn(List.of());
        assertTrue(newService(repository).respondersFor(sessionId, null, List.of()).isEmpty());
    }

    @Test
    @DisplayName("显式 asParticipantId（点了「对谁说」）胜过策略：只返回那一个")
    void explicitParticipantWinsOverPolicy() {
        UUID sessionId = UUID.randomUUID();
        UUID participantId = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        SessionParticipantRepository repository = mock(SessionParticipantRepository.class);
        SessionParticipant row = participant(principalId, SessionParticipant.RESPOND_MUTED);
        when(row.getId()).thenReturn(participantId);
        when(repository.findByIdAndSessionId(participantId, sessionId)).thenReturn(Optional.of(row));

        var responders = newService(repository).respondersFor(sessionId, participantId.toString(), List.of());
        assertEquals(1, responders.size());
        assertEquals(principalId, responders.get(0).principalId());
    }

    private static SessionParticipant participant(UUID principalId, String respondPolicy) {
        SessionParticipant row = mock(SessionParticipant.class);
        when(row.getId()).thenReturn(UUID.randomUUID());
        when(row.getPrincipalKind()).thenReturn(SessionParticipant.KIND_AGENT);
        when(row.getPrincipalId()).thenReturn(principalId);
        when(row.getRespondPolicy()).thenReturn(respondPolicy);
        when(row.getWakePolicy()).thenReturn(SessionParticipant.WAKE_ALL_MESSAGES);
        return row;
    }

    private static SessionResponderResolver newService(SessionParticipantRepository repository) {
        return new SessionResponderResolver(repository);
    }
}
