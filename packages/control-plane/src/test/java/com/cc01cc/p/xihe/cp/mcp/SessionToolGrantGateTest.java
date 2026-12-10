package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.mcp.entity.McpServer;
import com.cc01cc.p.xihe.cp.mcp.repository.McpServerRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionGrantService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** task-2207: the runtime gate removes tools the Session did not grant, built-ins excepted. */
class SessionToolGrantGateTest {

    private static final String WS = UUID.randomUUID().toString();
    private static final UUID REMOTE_ID = UUID.randomUUID();

    private final SessionGrantService grants = mock(SessionGrantService.class);
    private final McpServerRepository remotes = mock(McpServerRepository.class);
    private final SessionToolGrantGate gate = new SessionToolGrantGate(grants, remotes);

    @Test
    void noGrantKeepsEveryTool() {
        List<Map<String, Object>> tools = List.of(tool("read"), tool("write"));
        assertEquals(tools, gate.filter(WS, Optional.empty(), tools, Map.of()));
    }

    @Test
    void grantRemovesUngrantedServersAndTools() {
        McpServer github = new McpServer(WS, "github", "https://example.invalid");
        github.setId(REMOTE_ID);
        when(remotes.findById(REMOTE_ID)).thenReturn(Optional.of(github));
        SessionGrantService.GrantLimits limits = new SessionGrantService.GrantLimits(
                Set.of("github"), Set.of("read"), null, Set.of(), null, true);
        when(grants.allowsTool(limits, "read", "github")).thenReturn(true);
        when(grants.allowsTool(limits, "write", "github")).thenReturn(false);

        List<Map<String, Object>> tools = List.of(
                tool("read"), tool("write"), tool("list_directory"));
        Map<String, String> mapping = Map.of(
                "read", REMOTE_ID.toString(),
                "write", REMOTE_ID.toString(),
                "list_directory", "__system__");

        List<Map<String, Object>> kept = gate.filter(WS, Optional.of(limits), tools, mapping);
        assertEquals(List.of(tool("read"), tool("list_directory")), kept);
    }

    @Test
    void unmappedToolUnderARestrictingGrantIsDenied() {
        SessionGrantService.GrantLimits limits = new SessionGrantService.GrantLimits(
                Set.of("github"), null, null, Set.of(), null, true);
        assertFalse(gate.allows(WS, Optional.of(limits), "mystery", null));
    }

    @Test
    void builtinsAreNotNarrowedByTheGrant() {
        SessionGrantService.GrantLimits limits = new SessionGrantService.GrantLimits(
                Set.of(), Set.of(), null, Set.of(), null, true);
        assertTrue(gate.allows(WS, Optional.of(limits), "read_file", "__system__"));
        assertTrue(gate.allows(WS, Optional.of(limits), "skill_read", "__cp__"));
    }

    private static Map<String, Object> tool(String name) {
        return Map.of("name", name, "description", name);
    }
}
