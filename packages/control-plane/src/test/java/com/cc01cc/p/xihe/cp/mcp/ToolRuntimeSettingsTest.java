package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.policy.ToolDescriptorModel;
import com.cc01cc.p.xihe.cp.policy.ToolDescriptorRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolDescriptorService;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** task-2207: descriptor parameters are defaults on the real call, not a screen-only value. */
class ToolRuntimeSettingsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WS = UUID.randomUUID().toString();
    private static final String SESSION = UUID.randomUUID().toString();

    private final ToolDescriptorService descriptors = mock(ToolDescriptorService.class);
    private final ToolRuntimeSettings settings = new ToolRuntimeSettings(descriptors, JSON);

    @Test
    void fillsOnlyArgumentsTheModelOmitted() {
        when(descriptors.detail("execute_command", WS, SESSION)).thenReturn(resolved(
                ToolDescriptorRegistry.SOURCE_RUNTIME,
                Map.of("timeout", new ToolDescriptorModel.EffectiveValue(
                        "execute_command", "timeout", 30, "workspace", "layer"))));

        String applied = settings.applyDefaults(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"params\":{\"name\":\"execute_command\","
                        + "\"arguments\":{}}}", "execute_command", "user", WS, SESSION);
        assertTrue(applied.contains("\"timeout\":30"));
    }

    @Test
    void modelSuppliedValueWins() {
        when(descriptors.detail("execute_command", WS, SESSION)).thenReturn(resolved(
                ToolDescriptorRegistry.SOURCE_RUNTIME,
                Map.of("timeout", new ToolDescriptorModel.EffectiveValue(
                        "execute_command", "timeout", 30, "workspace", "layer"))));

        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"params\":{\"name\":\"execute_command\","
                + "\"arguments\":{\"timeout\":5}}}";
        assertEquals(body, settings.applyDefaults(body, "execute_command", "user", WS, SESSION));
    }

    @Test
    void mcpSchemasAreNeverMutated() {
        when(descriptors.detail("remote_tool", WS, SESSION)).thenReturn(resolved(
                ToolDescriptorRegistry.SOURCE_MCP,
                Map.of("timeout", new ToolDescriptorModel.EffectiveValue(
                        "remote_tool", "timeout", 30, "workspace", "layer"))));

        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"params\":{\"name\":\"remote_tool\","
                + "\"arguments\":{}}}";
        assertEquals(body, settings.applyDefaults(body, "remote_tool", "user", WS, SESSION));
    }

    @Test
    void disabledIdsOnlyCoverRuntimeTools() {
        ToolDescriptorModel.ResolvedTool disabled = resolved(
                ToolDescriptorRegistry.SOURCE_RUNTIME, Map.of(), false);
        ToolDescriptorModel.ResolvedTool mcp = resolved(ToolDescriptorRegistry.SOURCE_MCP, Map.of());
        when(descriptors.list("user", WS, SESSION)).thenReturn(List.of(disabled, mcp));

        assertEquals(List.of("tool"), List.copyOf(settings.disabledIds("user", WS, SESSION)));
        assertFalse(settings.disabledIds("user", WS, SESSION).isEmpty());
    }

    private static ToolDescriptorModel.ResolvedTool resolved(String source,
                                                             Map<String, ToolDescriptorModel.EffectiveValue> values) {
        return resolved(source, values, true);
    }

    private static ToolDescriptorModel.ResolvedTool resolved(
            String source, Map<String, ToolDescriptorModel.EffectiveValue> values, boolean enabled) {
        return new ToolDescriptorModel.ResolvedTool(
                new ToolDescriptorModel.DescriptorView("tool", "Tool", "d", source,
                        JSON.createObjectNode(), Map.of(), Map.of(), List.of(), "action:read",
                        enabled, 1L),
                values, List.of());
    }
}
