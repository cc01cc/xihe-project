package com.cc01cc.p.xihe.cp.chat;

import org.springframework.jdbc.core.JdbcTemplate;

import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;

import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunTraceControllerIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private SessionRepository sessionRepository;
    @Autowired private ChatRunRepository chatRunRepository;

    private User owner;
    private Workspace workspace;
    private Session session;
    private ChatRun run;
    private User workspaceMember;
    private Workspace otherWorkspace;

    @BeforeEach
    void createOwnerRunFixture() {
        owner = userRepository.saveAndFlush(new User("run-trace-api-owner-" + UUID.randomUUID() + "@test.com",
                "test-hash", "Run Trace API owner"));
        workspace = workspaceRepository.saveAndFlush(
                TestDataFactory.directAttachWorkspace("Run Trace API owner workspace"));
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), owner.getId().toString(), WorkspaceRole.OWNER);

        session = new Session(workspace.getId().toString(), owner.getId().toString(),
                "Run Trace API session");
        session.setId(UUID.randomUUID());
        session = sessionRepository.saveAndFlush(session);

        run = new ChatRun(UUID.randomUUID().toString(), session.getId().toString(),
                owner.getId().toString(), workspace.getId().toString(),
                "run-trace-api-" + UUID.randomUUID(), "request-hash",
                "test-provider", "test-model", "workspace", "succeeded");
        run.setOrigin(ChatRun.ORIGIN_USER_SUBMISSION);
        run.setTerminalOutcome("success");
        run.setTerminalAt(Instant.now().minusSeconds(1));
        run = chatRunRepository.saveAndFlush(run);
    }

    @AfterEach
    void deleteOwnerRunFixture() {
        if (run != null) {
            chatRunRepository.deleteById(run.getId());
        }
        if (session != null) {
            sessionRepository.deleteById(session.getId());
        }
        if (workspaceMember != null && workspace != null) {
            workspaceFixture.unbindWorkspaceRole(workspace.getId().toString(),
                    workspaceMember.getId().toString());
        }
        if (otherWorkspace != null && owner != null) {
            workspaceFixture.unbindWorkspace(otherWorkspace.getId());
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, otherWorkspace.getId());
        }
        if (workspace != null && owner != null) {
            workspaceFixture.unbindWorkspace(workspace.getId());
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, workspace.getId());
        }
        if (workspaceMember != null) {
            userRepository.deleteById(workspaceMember.getId());
        }
        if (owner != null) {
            userRepository.deleteById(owner.getId());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void traceRouteEnforcesBearerRunOwnerWorkspaceMembershipAndCurrentSession() {
        String tracePath = "/api/v1/chat/runs/" + run.getId() + "/trace";

        ResponseEntity<Map> unauthenticated = restClient.exchange(
                url(tracePath), HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), Map.class);
        assertProblemEnvelope(unauthenticated, HttpStatus.UNAUTHORIZED);

        String ownerToken = token(owner, workspace);
        ResponseEntity<Map> ownerResponse = getTrace(tracePath, ownerToken);
        assertEquals(HttpStatus.OK, ownerResponse.getStatusCode());
        assertEquals(run.getId().toString(), ownerResponse.getBody().get("runId"));
        assertEquals(
                Set.of("asOf", "completeness", "events", "nextCursor", "provenance", "runId", "sources"),
                ownerResponse.getBody().keySet(),
                "trace wire keys are owned by the CP contract");
        Map<String, Object> provenance = (Map<String, Object>) ownerResponse.getBody().get("provenance");
        assertEquals(
                Set.of("apiTypeId", "apiTypeVersion", "connectionRevision", "contextTemplateId",
                        "contextTemplateLayer", "contextTemplateVersion", "providerConnectionId", "status"),
                provenance.keySet(),
                "provenance wire keys are owned by the CP contract");
        List<Map<String, Object>> events = (List<Map<String, Object>>) ownerResponse.getBody().get("events");
        assertTrue(events.stream().anyMatch(event ->
                "chat_run".equals(event.get("source"))
                        && "run.lifecycle".equals(event.get("kind"))
                        && "completed".equals(event.get("status"))));
        assertEquals(
                Set.of("durationMs", "errorCode", "eventId", "kind", "modelId", "occurredAt",
                        "providerId", "references", "source", "status", "toolName", "usage"),
                events.get(0).keySet(),
                "trace event wire keys are owned by the CP contract");

        assertProblem(getTrace("/api/v1/chat/runs/not-a-uuid/trace", ownerToken),
                HttpStatus.NOT_FOUND, "RUN_NOT_FOUND");
        assertProblem(getTrace("/api/v1/chat/runs/" + UUID.randomUUID() + "/trace", ownerToken),
                HttpStatus.NOT_FOUND, "RUN_NOT_FOUND");

        workspaceMember = userRepository.saveAndFlush(new User("run-trace-api-member-" + UUID.randomUUID() + "@test.com",
                "test-hash", "Run Trace API workspace member"));
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), workspaceMember.getId().toString(), WorkspaceRole.MEMBER);
        assertProblem(getTrace(tracePath, token(workspaceMember, workspace)),
                HttpStatus.FORBIDDEN, "FORBIDDEN");

        otherWorkspace = workspaceRepository.saveAndFlush(
                TestDataFactory.directAttachWorkspace("Run Trace API second workspace"));
        workspaceFixture.bindWorkspaceRole(otherWorkspace.getId().toString(), owner.getId().toString(), WorkspaceRole.OWNER);
        assertProblem(getTrace(tracePath, token(owner, otherWorkspace)),
                HttpStatus.FORBIDDEN, "FORBIDDEN");

        Session archived = sessionRepository.findById(session.getId()).orElseThrow();
        archived.setArchived(true);
        sessionRepository.saveAndFlush(archived);
        assertProblem(getTrace(tracePath, ownerToken), HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND");
    }

    private String token(User user, Workspace tokenWorkspace) {
        // PLAN-0610 W4a: no users.role to copy into the claim; the claim is a compatibility
        // carrier only (W1b) and no decision reads it.
        return jwtTokenProvider.createAccessToken(user.getId().toString(), user.getEmail(),
                "USER", tokenWorkspace.getId().toString(), 0);
    }

    private ResponseEntity<Map> getTrace(String path, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearerToken);
        return restClient.exchange(url(path), HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }

    private static void assertProblem(ResponseEntity<Map> response, HttpStatus status, String code) {
        assertProblemEnvelope(response, status);
        assertEquals(code, response.getBody().get("code"));
    }

    private static void assertProblemEnvelope(ResponseEntity<Map> response, HttpStatus status) {
        assertEquals(status, response.getStatusCode());
        Map<?, ?> body = assertInstanceOf(Map.class, response.getBody());
        assertNotNull(body.get("code"));
        assertNotNull(body.get("requestId"));
    }
}
