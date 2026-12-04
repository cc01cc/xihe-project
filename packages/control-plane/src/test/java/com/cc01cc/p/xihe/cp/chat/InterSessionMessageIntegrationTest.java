package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.chat.intersession.InterSessionMessageService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1880: the inter-session message plane against real PostgreSQL.
 *
 * <p>The unit test pins the wire/service contract; this test pins the V254 transaction and the
 * durable row transitions. It deliberately exercises the tree walk, owner check, the default
 * {@code context_eligible=false}, explicit injection, and the audit records through the real
 * repositories and JDBC.</p>
 */
class InterSessionMessageIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private InterSessionMessageService messages;

    @Autowired
    private UserRepository users;

    @Autowired
    private WorkspaceRepository workspaces;

    @Autowired
    private SessionRepository sessions;

    @Autowired
    private ChatRunRepository runs;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<String> workspaceIds = new ArrayList<>();
    private final List<String> userIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String workspaceId : workspaceIds) {
            TestWorkspaceCleanup.deleteWorkspaceData(jdbcTemplate, workspaceId);
            jdbcTemplate.update("DELETE FROM grant_preset_bindings WHERE scope_type = 'workspace'"
                    + " AND CAST(scope_id AS VARCHAR) = ?", workspaceId);
            if (workspaces.existsById(UUID.fromString(workspaceId))) {
                workspaces.deleteById(UUID.fromString(workspaceId));
            }
        }
        for (String userId : userIds) {
            if (users.existsById(UUID.fromString(userId))) {
                users.deleteById(UUID.fromString(userId));
            }
        }
        workspaceIds.clear();
        userIds.clear();
    }

    @Test
    void explicitReadAndInjectLeaveTheDirectedRowDurableAndAuditable() {
        Fixture fixture = fixture();
        InterSessionMessageService.MessageRow sent = messages.sendFromRun(
                fixture.sourceRun().getId().toString(), fixture.target().getId().toString(),
                "  inspect the build  ");

        assertFalse(sent.contextEligible(), "rows are never context eligible by default");
        assertEquals("inspect the build", sent.body());
        assertEquals(Boolean.FALSE, jdbcTemplate.queryForObject(
                "SELECT context_eligible FROM inter_session_messages WHERE id = ?",
                Boolean.class, sent.id()));

        List<InterSessionMessageService.MessageRow> listed =
                messages.listForRun(fixture.targetRun().getId().toString(), 20);
        assertEquals(1, listed.size());
        assertNull(listed.getFirst().injectedAt(), "listing must not inject");
        assertNull(listed.getFirst().injectedRunId());

        assertTrue(messages.markInjectedForRun(fixture.targetRun().getId().toString(),
                sent.id().toString()), "the first explicit pull records the run");
        assertFalse(messages.markInjectedForRun(fixture.targetRun().getId().toString(),
                sent.id().toString()), "the injection marker is idempotent");

        UUID injectedRunId = jdbcTemplate.queryForObject(
                "SELECT injected_run_id FROM inter_session_messages WHERE id = ?",
                UUID.class, sent.id());
        assertEquals(fixture.targetRun().getId(), injectedRunId);
        assertEquals(1, auditCount("inter_session_message_sent", sent.id().toString()));
        assertEquals(1, auditCount("inter_session_message_injected", sent.id().toString()));
        assertEquals(1, auditCount("inter_session_message_read",
                fixture.target().getId().toString()));
    }

    @Test
    void treeWorkspaceAndOwnerMismatchesFailBeforeInsert() {
        Fixture fixture = fixture();
        User otherOwner = user("inter-session-other");
        Workspace otherWorkspace = workspaceFixture.createOwnedWorkspace(
                "Inter-session other workspace", otherOwner.getId().toString());
        workspaceIds.add(otherWorkspace.getId().toString());
        Session otherRoot = session(otherWorkspace, otherOwner, "other root", null);
        Session otherTarget = session(otherWorkspace, otherOwner, "other target", otherRoot);
        Workspace fixtureWorkspace = workspaces.findById(
                UUID.fromString(fixture.workspaceId())).orElseThrow();
        User fixtureOwner = users.findById(UUID.fromString(fixture.ownerId())).orElseThrow();

        Session outOfTree = session(fixtureWorkspace, fixtureOwner, "out of tree", otherRoot);
        Session foreignOwner = session(fixtureWorkspace, otherOwner, "foreign owner",
                fixture.root());

        assertEquals("INTER_SESSION_OUT_OF_TREE", refusedCode(
                fixture, outOfTree.getId().toString()));
        assertEquals("INTER_SESSION_WORKSPACE_MISMATCH", refusedCode(
                fixture, otherTarget.getId().toString()));
        assertEquals("INTER_SESSION_OWNER_MISMATCH", refusedCode(
                fixture, foreignOwner.getId().toString()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM inter_session_messages WHERE workspace_id = CAST(? AS UUID)",
                Integer.class, fixture.workspaceId()));
    }

    private String refusedCode(Fixture fixture, String targetSessionId) {
        CpApiException refused = assertThrows(CpApiException.class, () ->
                messages.sendFromRun(fixture.sourceRun().getId().toString(), targetSessionId,
                        "must not land"));
        return refused.getCode();
    }

    private int auditCount(String action, String resourceId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = ? AND resource_id = ?",
                Integer.class, action, resourceId);
        return count == null ? 0 : count;
    }

    private Fixture fixture() {
        User owner = user("inter-session-owner");
        Workspace workspace = workspaceFixture.createOwnedWorkspace(
                "Inter-session workspace", owner.getId().toString());
        workspaceIds.add(workspace.getId().toString());
        Session root = session(workspace, owner, "root", null);
        Session source = session(workspace, owner, "source", root);
        Session target = session(workspace, owner, "target", root);
        ChatRun sourceRun = run(source, owner, workspace);
        ChatRun targetRun = run(target, owner, workspace);
        return new Fixture(workspace.getId().toString(), owner.getId().toString(), root,
                source, target, sourceRun, targetRun);
    }

    private User user(String prefix) {
        User user = users.save(new User(prefix + "-" + UUID.randomUUID() + "@test.com",
                "hash", prefix));
        userIds.add(user.getId().toString());
        return user;
    }

    private Session session(Workspace workspace, User owner, String title, Session parent) {
        Session session = new Session(workspace.getId().toString(), owner.getId().toString(), title);
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(tools.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .putObject("values"));
        if (parent != null) {
            session.setKind(Session.KIND_SPAWN);
            session.setSpawnedFromSessionId(parent.getId());
            session.setSpawnedFromRunId(UUID.randomUUID());
            session.setSpawnedAt(Instant.now());
        }
        return sessions.saveAndFlush(session);
    }

    private ChatRun run(Session session, User owner, Workspace workspace) {
        String id = UUID.randomUUID().toString();
        ChatRun run = new ChatRun(id, session.getId().toString(), owner.getId().toString(),
                workspace.getId().toString(), "inter-session-it-" + id,
                "inter-session-it-hash-" + id, "provider", "model", "workspace", "running");
        return runs.saveAndFlush(run);
    }

    private record Fixture(String workspaceId, String ownerId, Session root, Session source,
                           Session target, ChatRun sourceRun, ChatRun targetRun) {
    }
}
