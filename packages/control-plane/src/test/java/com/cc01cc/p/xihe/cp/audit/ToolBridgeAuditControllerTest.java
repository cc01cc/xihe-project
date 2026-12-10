package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.auth.RunTokenContext;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.TestingAuthenticationToken;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-2235: the bridge's own audit write path.
 *
 * <p>The controller must never let a caller name another run's session. A run token is checked
 * against the ChatRun row; the instance-wide service token is accepted only with the run header
 * and still reads session/workspace/owner from the row. Details stay bounded tokens.</p>
 */
class ToolBridgeAuditControllerTest {

    private final AuditLogger audit = mock(AuditLogger.class);
    private final ChatRunRepository chatRuns = mock(ChatRunRepository.class);
    private final ToolBridgeAuditController controller = new ToolBridgeAuditController(audit, chatRuns);

    private static ChatRun run(UUID runId, UUID sessionId, UUID workspaceId, UUID userId) {
        ChatRun row = new ChatRun();
        row.setId(runId);
        row.setSessionId(sessionId.toString());
        row.setWorkspaceId(workspaceId.toString());
        row.setUserId(userId.toString());
        return row;
    }

    @Test
    void runTokenWritesOneBoundedSearchRow() {
        UUID runId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        when(chatRuns.findById(runId)).thenReturn(Optional.of(
                run(runId, sessionId, workspaceId, userId)));
        when(audit.recordDurableChange(org.mockito.ArgumentMatchers.eq(userId.toString()),
                org.mockito.ArgumentMatchers.eq(workspaceId.toString()),
                org.mockito.ArgumentMatchers.eq("tool_bridge_search"),
                org.mockito.ArgumentMatchers.eq("tool_bridge"),
                org.mockito.ArgumentMatchers.eq(sessionId.toString()),
                org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(UUID.randomUUID());

        AgentRunTokenAuthentication auth = AgentRunTokenAuthentication.of(
                new RunTokenContext(UUID.randomUUID(), runId, sessionId, workspaceId, null));
        ResponseEntity<?> response = controller.record(auth, null, null,
                new ToolBridgeAuditController.ToolBridgeEvent(
                        "tool_search", "ok", null, null, null, null,
                        "abc123", 12, 2, 40, null));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).recordDurableChange(any(), any(), any(), any(), any(), detail.capture());
        assertTrue(detail.getValue().contains("runId=" + runId));
        assertTrue(detail.getValue().contains("queryHash=abc123"));
        assertFalse(detail.getValue().contains("query="));
    }

    @Test
    void declaredSessionMustBelongToTheRun() {
        UUID runId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        when(chatRuns.findById(runId)).thenReturn(Optional.of(
                run(runId, sessionId, workspaceId, userId)));

        ResponseEntity<?> response = controller.record(
                new TestingAuthenticationToken("internal-service", null, "cap:internal_service"),
                runId.toString(), UUID.randomUUID().toString(),
                new ToolBridgeAuditController.ToolBridgeEvent(
                        "tool_call", "ok", "vendor_lookup", "mcp:vendor", "high",
                        "f".repeat(32), null, null, null, null, null));

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        verify(audit, never()).recordDurableChange(any(), any(), any(), any(), any(), any());
    }

    @Test
    void rejectionCarriesReasonAndNoParameters() {
        UUID runId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        when(chatRuns.findById(runId)).thenReturn(Optional.of(
                run(runId, sessionId, workspaceId, userId)));
        UUID auditId = UUID.randomUUID();
        when(audit.recordDurableChange(org.mockito.ArgumentMatchers.eq(userId.toString()),
                org.mockito.ArgumentMatchers.eq(workspaceId.toString()),
                org.mockito.ArgumentMatchers.eq("tool_bridge_refuse"),
                org.mockito.ArgumentMatchers.eq("tool_bridge"),
                org.mockito.ArgumentMatchers.eq(sessionId.toString()),
                org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(auditId);

        ResponseEntity<?> response = controller.record(
                new TestingAuthenticationToken("internal-service", null, "cap:internal_service"),
                runId.toString(), null,
                new ToolBridgeAuditController.ToolBridgeEvent(
                        "tool_call", "rejected", "vendor_lookup", "mcp:vendor", "high",
                        "f".repeat(32), null, null, null, null,
                        "schema changed; search again"));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(((Map<?, ?>) response.getBody()).get("id"));
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).recordDurableChange(any(), any(), any(), any(), any(), detail.capture());
        assertTrue(detail.getValue().contains("reason=schema changed"));
        assertTrue(detail.getValue().contains("schemaFingerprint="));
    }

    @Test
    void missingRunIsRefused() {
        ResponseEntity<?> response = controller.record(
                new TestingAuthenticationToken("internal-service", null, "cap:internal_service"),
                null, null, null);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        verify(audit, never()).recordDurableChange(any(), any(), any(), any(), any(), any());
    }
}
