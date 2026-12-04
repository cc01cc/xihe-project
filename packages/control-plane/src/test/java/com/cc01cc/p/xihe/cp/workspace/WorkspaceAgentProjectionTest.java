package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.service.AgentMemoryService;
import com.cc01cc.p.xihe.cp.service.AgentMemoryWriteAuthorizer;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalBindingAuthority;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.service.AgentSpawnSessionReadService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-1854: the first-run wizard verifies the seeded Lead through
 * {@code GET /workspaces/{id}/agents}. This test pins the projection itself without loading a
 * Spring context, so a missing field cannot be hidden by a different read face.
 */
class WorkspaceAgentProjectionTest {

    private final UUID actor = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private AgentPrincipalService agentPrincipalService;
    private ConfigService configService;
    private WorkspaceAgentController controller;

    @BeforeEach
    void setUp() {
        agentPrincipalService = mock(AgentPrincipalService.class);
        configService = mock(ConfigService.class);
        controller = new WorkspaceAgentController(
                agentPrincipalService,
                mock(AgentMemoryService.class),
                mock(AgentMemoryWriteAuthorizer.class),
                mock(AgentSpawnSessionReadService.class),
                mock(AgentPrincipalBindingAuthority.class),
                configService,
                new ObjectMapper(),
                mock(AuditLogger.class));
        TenantContext.setUserId(actor.toString());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void listCarriesModelIntentAndKeepsMissingAsNull() {
        UUID boundId = UUID.randomUUID();
        UUID missingId = UUID.randomUUID();
        UUID halfId = UUID.randomUUID();
        when(configService.resolve("agent-config", "defaultAgentPrincipalId", actor, workspaceId))
                .thenReturn(boundId.toString());
        when(agentPrincipalService.listWorkspaceAgents(actor.toString(), workspaceId))
                .thenReturn(List.of(
                        view(boundId, "Lead", "deepseek", "deepseek-flash"),
                        view(missingId, "NoModel", null, null),
                        view(halfId, "HalfModel", "deepseek", null)));

        ResponseEntity<?> response = controller.list(workspaceId.toString(), null);

        assertEquals(200, response.getStatusCode().value());
        Map<?, ?> body = (Map<?, ?>) response.getBody();
        List<?> agents = (List<?>) body.get("agents");
        assertEquals(3, agents.size(), String.valueOf(body));

        Map<?, ?> bound = (Map<?, ?>) agents.get(0);
        assertEquals("Lead", bound.get("name"));
        assertEquals("deepseek", bound.get("defaultModelProvider"));
        assertEquals("deepseek-flash", bound.get("defaultModelName"));
        assertEquals(true, bound.get("isDefault"));

        Map<?, ?> missing = (Map<?, ?>) agents.get(1);
        assertTrue(missing.containsKey("defaultModelProvider"),
                "the key must exist so callers can tell null from an old server: " + missing);
        assertTrue(missing.containsKey("defaultModelName"));
        assertNull(missing.get("defaultModelProvider"));
        assertNull(missing.get("defaultModelName"));
        assertEquals(false, missing.get("isDefault"));

        // A half-present pair must pass through unchanged: the server never fills the missing
        // half from the other, so the wizard's two-sided non-blank check still fails closed.
        Map<?, ?> half = (Map<?, ?>) agents.get(2);
        assertEquals("deepseek", half.get("defaultModelProvider"));
        assertNull(half.get("defaultModelName"));
    }

    private AgentPrincipalService.WorkspaceAgentView view(UUID principalId, String name,
                                                          String provider, String model) {
        return new AgentPrincipalService.WorkspaceAgentView(
                principalId, name, null, null, Instant.now(), AgentPrincipal.ORIGIN_USER,
                null, true, false, null, null, List.of(), "explicit", provider, model);
    }
}
