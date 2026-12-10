package com.cc01cc.p.xihe.cp.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import com.cc01cc.p.xihe.cp.config.TenantContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ActiveProfiles("h2")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class McpProxyControllerTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.integration.WorkspaceFixture workspaceFixture;

    @Autowired
    private McpProxyController controller;

    @Autowired
    private com.cc01cc.p.xihe.cp.mcp.repository.McpToolAliasRepository aliasRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService workspaceService;
    @AfterEach
    void clearTenantContext() {
        TenantContext.clear();
    }

    @Test
    void controllerLoads() {
        assertNotNull(controller);
    }

    @Test
    void extractToolName_returnsNullOnNonToolCall() {
        String body = "{\"method\":\"initialize\"}";
        String toolName = invokeExtractToolName(body);
        assertNull(toolName);
    }

    @Test
    void extractToolName_returnsNameOnToolCall() {
        String body = "{\"method\":\"tools/call\",\"params\":{\"name\":\"read_file\"}}";
        String toolName = invokeExtractToolName(body);
        assertEquals("read_file", toolName);
    }

    @Test
    void extractMethod_parsesCorrectly() {
        String body = "{\"method\":\"tools/list\"}";
        String method = invokeExtractMethod(body);
        assertEquals("tools/list", method);
    }

    /**
     * PLAN-0610 W1b-2a put {@code @PreAuthorize} on the controller methods, so the autowired bean is a
     * CGLIB proxy. Spring builds that proxy without running the constructor, so every instance field
     * on the proxy is null — reflecting a <i>private</i> method on it dereferences a null
     * {@code objectMapper}. Private members belong to the target, so unwrap first.
     */
    private Object target() {
        return org.springframework.test.util.AopTestUtils.getUltimateTargetObject(controller);
    }

    private String invokeExtractToolName(String body) {
        try {
            var field = McpProxyController.class.getDeclaredMethod("extractToolName", String.class);
            field.setAccessible(true);
            return (String) field.invoke(target(), body);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void tenantContext_workspacePath_storedAndRetrieved() {
        com.cc01cc.p.xihe.cp.config.TenantContext.setWorkspacePath("/data/xihe/workspaces/test123");
        com.cc01cc.p.xihe.cp.config.TenantContext.setWorkspaceId("ws-test123");

        assertEquals("/data/xihe/workspaces/test123", com.cc01cc.p.xihe.cp.config.TenantContext.getWorkspacePath());
        assertEquals("ws-test123", com.cc01cc.p.xihe.cp.config.TenantContext.getWorkspaceId());

        com.cc01cc.p.xihe.cp.config.TenantContext.clear();
    }

    @Test
    void tenantContext_nullWorkspacePath_afterClear() {
        com.cc01cc.p.xihe.cp.config.TenantContext.clear();
        assertNull(com.cc01cc.p.xihe.cp.config.TenantContext.getWorkspacePath());
        assertNull(com.cc01cc.p.xihe.cp.config.TenantContext.getWorkspaceId());
    }

    private String invokeExtractMethod(String body) {
        try {
            var field = McpProxyController.class.getDeclaredMethod("extractMethod", String.class);
            field.setAccessible(true);
            return (String) field.invoke(target(), body);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // PLAN-0537: the logical MCP is stateless; CP no longer signs or verifies
    // session ids, so the former signSessionId/verifySessionId cases are gone.

    // PLAN-242 M2: sticky naming is conflict-only and deterministic.
    @Test
    void stickyIssuedName_bareWhenFree() {
        assertEquals("read_file", McpProxyController.stickyIssuedName("github", "read_file", true));
    }

    @Test
    void stickyIssuedName_qualifiedOnConflict() {
        assertEquals("github__read_file", McpProxyController.stickyIssuedName("github", "read_file", false));
    }

    @Test
    void backendFromIssued_roundTrip() {
        assertEquals("read_file", McpProxyController.backendFromIssued("github__read_file"));
        assertEquals("read_file", McpProxyController.backendFromIssued("read_file"));
        assertNull(McpProxyController.backendFromIssued(null));
    }

    // PLAN-242 M2.4: alias rows persist (sticky source of truth) and bare +
    // prefixed issues for one backend coexist without promotion.
    @Test
    void aliasRepository_roundTrip() {
        String owner = java.util.UUID.randomUUID().toString();
        String wsId = workspaceFixture.createOwnedWorkspace("alias-test", owner).getId().toString();
        java.util.UUID wsUuid = java.util.UUID.fromString(wsId);

        aliasRepository.save(new com.cc01cc.p.xihe.cp.mcp.entity.McpToolAlias(
                wsId, "ask_question", java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()).toString(), "ask_question", 1L));
        aliasRepository.save(new com.cc01cc.p.xihe.cp.mcp.entity.McpToolAlias(
                wsId, "github__ask_question", java.util.UUID.nameUUIDFromBytes("github".getBytes()).toString(), "ask_question", 1L));

        assertTrue(aliasRepository.findByWorkspaceIdAndIssuedName(UUID.fromString(wsId), "ask_question").isPresent());
        assertEquals(2, aliasRepository.findByWorkspaceId(wsUuid).size());
    }

    // ── PLAN-0366 T1.2：toolServerCache 非 2xx 失效 ────────────────────────

    @Test
    void stdioToolsFailureEvictsOnlyThatServerMappings() {
        Map<String, String> mapping = new ConcurrentHashMap<>();
        mapping.put("sys_tool", "__system__");
        mapping.put("a_tool", "server-a");
        mapping.put("b_tool", "server-b");
        List<Map<String, Object>> allTools = new ArrayList<>();
        Set<String> seenNames = new HashSet<>(Set.of("sys_tool", "a_tool", "b_tool"));

        controller.mergeStdioServerTools("ws-1", "server-a",
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("{\"error\":\"boom\"}"),
                mapping, allTools, seenNames);

        assertFalse(mapping.containsKey("a_tool"), "failed server must not keep stale mappings");
        assertEquals("server-b", mapping.get("b_tool"), "other servers keep their mappings");
        assertEquals("__system__", mapping.get("sys_tool"));
        assertTrue(seenNames.contains("b_tool"));
        assertTrue(allTools.isEmpty(), "a failed server contributes no tools");
    }

    @Test
    void stdioToolsSuccessMergesAndKeepsOtherServers() {
        Map<String, String> mapping = new ConcurrentHashMap<>();
        mapping.put("b_tool", "server-b");
        List<Map<String, Object>> allTools = new ArrayList<>();
        Set<String> seenNames = new HashSet<>(Set.of("b_tool"));
        String body = "{\"result\":{\"tools\":[{\"name\":\"a_new\",\"description\":\"x\"}]}}";

        // The catalog lookup keys workspace_id as UUID; a non-UUID placeholder fails the converter
        // before the (absent) policy row can answer "no stdio server".
        controller.mergeStdioServerTools(UUID.randomUUID().toString(), "server-a",
                ResponseEntity.ok(body), mapping, allTools, seenNames);

        assertEquals("server-a", mapping.get("a_new"));
        assertEquals("server-b", mapping.get("b_tool"));
        assertEquals(1, allTools.size());
        assertEquals("a_new", allTools.get(0).get("name"));
    }

    // ── PLAN-0630 M4 T4.1：CP-owned spawn_agent 工具 schema 快照 ─────────────

    /**
     * PLAN-0630 M4 T4.1: the CP-owned {@code spawn_agent} tool definition is a frozen wire contract
     * with the Agent consumer face. The two stable description phrases (delegation budget enforced
     * by CP; do not retry the same subtask after a budget refusal) are part of that contract — any
     * wording or shape change must update this snapshot deliberately, not silently.
     */
    @Test
    @SuppressWarnings("unchecked")
    void spawnAgentToolDefinition_schemaSnapshotMatchesTheFrozenWireShape() throws Exception {
        var method = McpProxyController.class.getDeclaredMethod("spawnAgentToolDefinition");
        method.setAccessible(true);
        Map<String, Object> tool = (Map<String, Object>) method.invoke(null);

        assertEquals(Set.of("name", "description", "inputSchema"), tool.keySet());
        assertEquals("spawn_agent", tool.get("name"));
        assertEquals("Create a child Agent Session in the current Workspace. The child inherits a "
                        + "narrowed permission snapshot. 预算由 CP 强制（delegation budget enforced by CP）；"
                        + "被拒后不要原样重试同一子任务（do not retry the same subtask after a budget refusal）",
                tool.get("description"));

        Map<String, Object> schema = (Map<String, Object>) tool.get("inputSchema");
        assertEquals(Set.of("type", "properties", "required", "additionalProperties"), schema.keySet());
        assertEquals("object", schema.get("type"));
        assertEquals(Boolean.FALSE, schema.get("additionalProperties"));
        assertEquals(List.of("prompt"), schema.get("required"));
        Map<String, Object> prompt =
                (Map<String, Object>) ((Map<String, Object>) schema.get("properties")).get("prompt");
        assertEquals(Map.of(
                "type", "string",
                "minLength", 1,
                "description", "The task for the child Agent"), prompt);
    }
}
