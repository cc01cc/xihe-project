package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.intersession.InterSessionMessageService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
    private AgentRunTokenService runTokens;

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
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspaceId);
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
        messages.listForRun(fixture.targetRun().getId().toString(), 20);
        messages.listForRun(fixture.targetRun().getId().toString(), 20);

        assertTrue(messages.markInjectedForRun(fixture.targetRun().getId().toString(),
                sent.id().toString()), "the first explicit pull records the run");
        assertFalse(messages.markInjectedForRun(fixture.targetRun().getId().toString(),
                sent.id().toString()), "the injection marker is idempotent");

        UUID injectedRunId = jdbcTemplate.queryForObject(
                "SELECT injected_run_id FROM inter_session_messages WHERE id = ?",
                UUID.class, sent.id());
        assertEquals(fixture.targetRun().getId(), injectedRunId);
        assertEquals(1, auditCount("inter_session_message_sent", sent.id().toString()));
        assertEquals(fixture.ownerId(), jdbcTemplate.queryForObject(
                "SELECT user_id FROM audit_logs WHERE action = 'inter_session_message_sent'"
                        + " AND resource_id = ?", String.class, sent.id().toString()));
        String sentDetail = jdbcTemplate.queryForObject(
                "SELECT details FROM audit_logs WHERE action = 'inter_session_message_sent'"
                        + " AND resource_id = ?", String.class, sent.id().toString());
        assertTrue(sentDetail.contains("\"fromRunId\":\""
                + fixture.sourceRun().getId() + "\",\"rootSessionId\""), sentDetail);
        assertTrue(sentDetail.contains("\"length\":17"), sentDetail);
        assertFalse(sentDetail.contains("inspect the build"), "the audit must not carry the body");
        assertEquals(1, auditCount("inter_session_message_injected", sent.id().toString()));
        assertEquals(1, auditCount("inter_session_message_read",
                fixture.target().getId().toString()));
    }

    @Test
    void userJwtWithoutInternalServiceCapCannotReadSendOrBypassWithMalformedRunPaths() {
        AuthResponse registered = registerUser("inter-session-http");
        String targetSessionId = UUID.randomUUID().toString();
        String path = "/internal/v1/chat/runs/" + UUID.randomUUID()
                + "/inter-session-messages";
        String token = registered.getAccessToken();

        ResponseEntity<String> list = exchange(token, HttpMethod.GET, path, null);
        assertEquals(403, list.getStatusCode().value(), list.getBody());
        assertTrue(list.getBody().contains("\"code\":\"FORBIDDEN\""), list.getBody());

        ResponseEntity<String> send = exchange(token, HttpMethod.POST, path,
                "{\"targetSessionId\":\"" + targetSessionId + "\",\"body\":\"nope\"}");
        assertEquals(403, send.getStatusCode().value(), send.getBody());

        ResponseEntity<String> malformed = exchange(token, HttpMethod.GET,
                "/internal/v1/chat/runs/not-a-uuid/inter-session-messages", null);
        assertEquals(403, malformed.getStatusCode().value(), malformed.getBody());

        ResponseEntity<String> missing = exchange(token, HttpMethod.GET,
                "/internal/v1/chat/runs/inter-session-messages", null);
        assertEquals(403, missing.getStatusCode().value(), missing.getBody());

        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM inter_session_messages WHERE to_session_id = ?",
                Integer.class, UUID.fromString(targetSessionId)));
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

    /**
     * task-2132: the run-scoped credential is admitted for its own run and rejected for a sibling
     * run on the real filter chain. The standalone controller test already pins the branch; this
     * proves the security filter produced an {@code AgentRunTokenAuthentication} with the
     * {@code cap:internal_service} authority and that the rejection happens before any service
     * call or write.
     */
    @Test
    void runScopedTokenIsAdmittedForItsOwnRunAndRejectedForAnotherRun() {
        Fixture fixture = fixture();
        AgentRunTokenService.IssuedToken token = runTokens.issue(
                fixture.sourceRun().getId(), fixture.source().getId(),
                UUID.fromString(fixture.workspaceId()), null,
                AgentRunTokenService.ISSUER_DISPATCH);

        ResponseEntity<String> own = exchangeRunLease(token.token(), HttpMethod.GET,
                "/internal/v1/chat/runs/" + fixture.sourceRun().getId()
                        + "/inter-session-messages", null);
        assertEquals(200, own.getStatusCode().value(), own.getBody());
        assertTrue(own.getBody().contains("\"runId\":\"" + fixture.sourceRun().getId() + "\""),
                own.getBody());

        ResponseEntity<String> other = exchangeRunLease(token.token(), HttpMethod.GET,
                "/internal/v1/chat/runs/" + fixture.targetRun().getId()
                        + "/inter-session-messages", null);
        assertEquals(403, other.getStatusCode().value(), other.getBody());
        assertTrue(other.getBody().contains("\"code\":\"RUN_LEASE_SCOPE_DENIED\""), other.getBody());
        assertEquals(0, auditCount("inter_session_message_read",
                fixture.target().getId().toString()),
                "a rejected run scope must not reach the service or write an audit row");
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

    private AuthResponse registerUser(String prefix) {
        ResponseEntity<AuthResponse> registered = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(prefix + "-" + UUID.randomUUID() + "@test.com",
                        com.cc01cc.p.xihe.cp.integration.TestDataFactory.PASSWORD, prefix),
                AuthResponse.class);
        assertEquals(201, registered.getStatusCode().value());
        AuthResponse body = registered.getBody();
        return body;
    }

    private ResponseEntity<String> exchange(String token, HttpMethod method, String path,
                                            String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> exchangeRunLease(String token, HttpMethod method, String path,
                                                    String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("x-xh-run-lease", token);
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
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
