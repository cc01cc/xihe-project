package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.intersession.InterSessionMessageService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1880: the durable inter-session message plane.
 *
 * <p>This is a unit test of the service contract: one directed row, {@code context_eligible=false}
 * by default, tree/workspace/run provenance refusals, and the explicit injection marker being the
 * only path that records a run. {@link InterSessionMessageIntegrationTest} pins the V254/V260
 * PostgreSQL rows, FK deletion behaviour and durable audit writes.</p>
 */
class InterSessionMessageServiceTest {

    private static final String WORKSPACE = "11111111-1111-4111-8111-111111111111";
    private static final String OTHER_WORKSPACE = "22222222-2222-4222-8222-222222222222";
    private static final String USER = "33333333-3333-4333-8333-333333333333";

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SessionRepository sessions = mock(SessionRepository.class);
    private final ChatRunRepository runs = mock(ChatRunRepository.class);
    private final DelegationBudgetService budget = mock(DelegationBudgetService.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final InterSessionMessageService service =
            new InterSessionMessageService(jdbc, sessions, runs, budget, audit);

    private Session root;
    private Session from;
    private Session to;
    private ChatRun fromRun;
    private ChatRun toRun;

    @BeforeEach
    void setUp() {
        root = session(WORKSPACE, "root", null);
        from = session(WORKSPACE, "from", Session.KIND_SPAWN);
        to = session(WORKSPACE, "to", Session.KIND_SPAWN);
        fromRun = run(from, "running");
        toRun = run(to, "running");
        when(sessions.findById(root.getId())).thenReturn(Optional.of(root));
        when(sessions.findById(from.getId())).thenReturn(Optional.of(from));
        when(sessions.findById(to.getId())).thenReturn(Optional.of(to));
        when(budget.rootSessionIdOf(root)).thenReturn(root.getId().toString());
        when(budget.rootSessionIdOf(from)).thenReturn(root.getId().toString());
        when(budget.rootSessionIdOf(to)).thenReturn(root.getId().toString());
        when(runs.findById(fromRun.getId())).thenReturn(Optional.of(fromRun));
        when(runs.findById(toRun.getId())).thenReturn(Optional.of(toRun));
        when(jdbc.update(contains("INSERT INTO inter_session_messages"), any(Object[].class)))
                .thenReturn(1);
        when(jdbc.update(contains("UPDATE inter_session_messages"), any(Object[].class)))
                .thenReturn(1);
    }

    @Test
    void sendPersistsADirectedRowThatIsNotContextEligible() {
        InterSessionMessageService.MessageRow row = service.send(WORKSPACE,
                root.getId().toString(), from.getId().toString(), fromRun.getId().toString(),
                to.getId().toString(), "  please inspect the build  ");

        assertFalse(row.contextEligible());
        assertEquals("please inspect the build", row.body());
        assertEquals(to.getId(), row.toSessionId());
        assertEquals(root.getId(), row.rootSessionId());
        org.mockito.ArgumentCaptor<String> detail = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(audit).recordDurableChange(eq(USER), eq(WORKSPACE),
                eq("inter_session_message_sent"), eq("inter_session_message"),
                eq(row.id().toString()), detail.capture());
        assertTrue(detail.getValue().contains(
                "\"fromRunId\":\"" + fromRun.getId() + "\",\"rootSessionId\""), detail.getValue());
        assertTrue(detail.getValue().contains("\"length\":24"), detail.getValue());
        assertFalse(detail.getValue().contains("please inspect the build"), detail.getValue());
    }

    @Test
    void refusesCrossWorkspaceAndOutOfTreeTargets() {
        Session foreign = session(OTHER_WORKSPACE, "foreign", Session.KIND_SPAWN);
        Session secondRoot = session(WORKSPACE, "second root", null);
        Session outOfTree = session(WORKSPACE, "out of tree", Session.KIND_SPAWN);
        when(sessions.findById(foreign.getId())).thenReturn(Optional.of(foreign));
        when(sessions.findById(outOfTree.getId())).thenReturn(Optional.of(outOfTree));
        when(budget.rootSessionIdOf(secondRoot)).thenReturn(secondRoot.getId().toString());
        when(budget.rootSessionIdOf(outOfTree)).thenReturn(secondRoot.getId().toString());

        CpApiException mismatch = assertThrows(CpApiException.class,
                () -> service.send(WORKSPACE, root.getId().toString(), from.getId().toString(),
                        null, foreign.getId().toString(), "cross workspace"));
        assertEquals("INTER_SESSION_WORKSPACE_MISMATCH", mismatch.getCode());

        CpApiException outOfTreeRefused = assertThrows(CpApiException.class,
                () -> service.send(WORKSPACE, root.getId().toString(), from.getId().toString(),
                        null, outOfTree.getId().toString(), "out of tree"));
        assertEquals("INTER_SESSION_OUT_OF_TREE", outOfTreeRefused.getCode());
    }

    @Test
    void refusesAnArchivedTargetAndARunFromAnotherSession() {
        to.setArchived(true);
        CpApiException archived = assertThrows(CpApiException.class,
                () -> service.send(WORKSPACE, root.getId().toString(), from.getId().toString(),
                        null, to.getId().toString(), "archived"));
        assertEquals("INTER_SESSION_SESSION_ARCHIVED", archived.getCode());
        to.setArchived(false);

        ChatRun wrongRun = run(to, "running");
        when(runs.findById(wrongRun.getId())).thenReturn(Optional.of(wrongRun));
        CpApiException runMismatch = assertThrows(CpApiException.class,
                () -> service.send(WORKSPACE, root.getId().toString(), from.getId().toString(),
                        wrongRun.getId().toString(), to.getId().toString(), "wrong run"));
        assertEquals("INTER_SESSION_RUN_MISMATCH", runMismatch.getCode());
    }

    @Test
    void refusesASessionOwnedByAnotherUser() {
        Session foreignOwner = session(WORKSPACE, "foreign owner", Session.KIND_SPAWN);
        foreignOwner.setUserId(UUID.randomUUID().toString());
        when(sessions.findById(foreignOwner.getId())).thenReturn(Optional.of(foreignOwner));

        CpApiException refused = assertThrows(CpApiException.class,
                () -> service.send(WORKSPACE, root.getId().toString(), from.getId().toString(),
                        null, foreignOwner.getId().toString(), "not my team"));
        assertEquals("INTER_SESSION_OWNER_MISMATCH", refused.getCode());
    }

    @Test
    void listForTargetReturnsOnlyTheNamedSession() {
        InterSessionMessageService.MessageRow row = message(to, "to target");
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(row));

        List<InterSessionMessageService.MessageRow> rows =
                service.listForTarget(to.getId().toString(), 20);

        assertEquals(1, rows.size());
        assertEquals("to target", rows.getFirst().body());
        assertEquals(to.getId(), rows.getFirst().toSessionId());
    }

    @Test
    void listForRunRecordsOnlyTheFirstReadInTheViewerWindow() {
        InterSessionMessageService.MessageRow row = message(to, "poll safely");
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(row));

        service.listForRun(toRun.getId().toString(), 20);
        service.listForRun(toRun.getId().toString(), 20);
        service.listForRun(toRun.getId().toString(), 20);

        verify(audit, times(1)).recordDurableChange(eq(USER), eq(WORKSPACE),
                eq("inter_session_message_read"), eq("inter_session_message"),
                eq(to.getId().toString()), contains("\"runId\":\"" + toRun.getId() + "\""));
    }

    @Test
    void markInjectedRecordsTheRunExactlyOnce() {
        InterSessionMessageService.MessageRow row = message(to, "pull me explicitly");
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(row));
        when(jdbc.update(contains("UPDATE inter_session_messages"), any(Object[].class)))
                .thenReturn(1, 0);

        assertTrue(service.markInjected(row.id().toString(), toRun.getId().toString()));
        assertFalse(service.markInjected(row.id().toString(), toRun.getId().toString()));
    }

    @Test
    void markInjectedRejectsARunFromAnotherSession() {
        InterSessionMessageService.MessageRow row = message(to, "targeted");
        ChatRun wrongRun = run(from, "running");
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(row));
        when(runs.findById(wrongRun.getId())).thenReturn(Optional.of(wrongRun));

        CpApiException refused = assertThrows(CpApiException.class,
                () -> service.markInjected(row.id().toString(), wrongRun.getId().toString()));

        assertEquals("INTER_SESSION_INJECTION_TARGET_MISMATCH", refused.getCode());
    }

    private InterSessionMessageService.MessageRow message(Session target, String body) {
        return new InterSessionMessageService.MessageRow(UUID.randomUUID(), UUID.fromString(WORKSPACE),
                root.getId(), from.getId(), fromRun.getId(), target.getId(), body, false,
                Instant.now(), null, null);
    }

    private Session session(String workspace, String title, String kind) {
        Session session = new Session(workspace, USER, title);
        session.setId(UUID.randomUUID());
        session.setKind(kind);
        return session;
    }

    private ChatRun run(Session session, String status) {
        String id = UUID.randomUUID().toString();
        return new ChatRun(id, session.getId().toString(), USER, session.getWorkspaceId(),
                "inter-session-" + id, "hash-" + id, "provider", "model", "workspace", status);
    }
}
