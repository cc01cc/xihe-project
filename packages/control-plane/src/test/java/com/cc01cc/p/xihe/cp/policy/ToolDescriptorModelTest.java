package com.cc01cc.p.xihe.cp.policy;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** task-1857: the three-layer resolver and the real built-in census. */
class ToolDescriptorModelTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void sessionValueWinsThenWorkspaceDefaultThenInstanceDefault() {
        ToolDescriptorModel.DescriptorView descriptor = descriptor(
                "{\"timeout\":30}",
                "{\"timeout\":{\"min\":1,\"max\":30,\"allowed\":[],"
                        + "\"workspaceConfigurable\":true,\"sessionConfigurable\":true,\"unit\":\"s\"}}");
        ToolDescriptorModel.LayerState instance = ToolDescriptorModel.layer(
                "instance", "{}", "{}", 1, json);
        ToolDescriptorModel.LayerState workspace = ToolDescriptorModel.layer(
                "workspace", "{\"timeout\":20}", "{\"timeout\":{\"min\":5,\"max\":25,\"allowed\":[],"
                        + "\"workspaceConfigurable\":true,\"sessionConfigurable\":true,\"unit\":\"s\"}}",
                2, json);
        ToolDescriptorModel.LayerState session = ToolDescriptorModel.layer(
                "session", "{\"timeout\":10}", "{}", 3, json);

        ToolDescriptorModel.ResolvedTool resolved = ToolDescriptorModel.resolve(
                descriptor, instance, workspace, session, json);

        assertEquals(10L, resolved.effectiveValues().get("timeout").value());
        assertEquals("session", resolved.effectiveValues().get("timeout").sourceLayer());
        assertEquals("sessionValue", resolved.effectiveValues().get("timeout").valueSource());

        ToolDescriptorModel.ResolvedTool noSession = ToolDescriptorModel.resolve(
                descriptor, instance, workspace, null, json);
        assertEquals(20L, noSession.effectiveValues().get("timeout").value());
        assertEquals("workspace", noSession.effectiveValues().get("timeout").sourceLayer());
        assertEquals("workspaceDefault", noSession.effectiveValues().get("timeout").valueSource());

        ToolDescriptorModel.ResolvedTool defaultsOnly = ToolDescriptorModel.resolve(
                descriptor, instance, null, null, json);
        assertEquals(30L, defaultsOnly.effectiveValues().get("timeout").value());
        assertEquals("instance", defaultsOnly.effectiveValues().get("timeout").sourceLayer());
        assertEquals("instanceDefault", defaultsOnly.effectiveValues().get("timeout").valueSource());
    }

    @Test
    void workspaceCanOnlyNarrowAndSessionCannotDefineBounds() {
        ToolDescriptorModel.DescriptorView descriptor = descriptor(
                "{\"timeout\":30}",
                "{\"timeout\":{\"min\":1,\"max\":30,\"allowed\":[],"
                        + "\"workspaceConfigurable\":true,\"sessionConfigurable\":true,\"unit\":\"s\"}}");
        ToolDescriptorModel.LayerState instance = ToolDescriptorModel.layer(
                "instance", "{}", "{}", 1, json);

        ToolDescriptorModel.LayerState wideningMin = ToolDescriptorModel.layer(
                "workspace", "{}", "{\"timeout\":{\"min\":0,\"max\":30,\"allowed\":[],"
                        + "\"workspaceConfigurable\":true,\"sessionConfigurable\":true,\"unit\":\"s\"}}",
                2, json);
        ToolDescriptorModel.ValidationException widen = assertThrows(
                ToolDescriptorModel.ValidationException.class,
                () -> ToolDescriptorModel.resolve(descriptor, instance, wideningMin, null, json));
        assertEquals("TOOL_BOUND_WIDENING", widen.code());

        ToolDescriptorModel.LayerState outOfBounds = ToolDescriptorModel.layer(
                "session", "{\"timeout\":31}", "{}", 3, json);
        ToolDescriptorModel.ValidationException above = assertThrows(
                ToolDescriptorModel.ValidationException.class,
                () -> ToolDescriptorModel.resolve(descriptor, instance, null, outOfBounds, json));
        assertEquals("TOOL_VALUE_ABOVE_MAX", above.code());

        ToolDescriptorModel.LayerState unknown = ToolDescriptorModel.layer(
                "session", "{\"path\":\"/tmp\"}", "{}", 4, json);
        ToolDescriptorModel.ValidationException unknownParam = assertThrows(
                ToolDescriptorModel.ValidationException.class,
                () -> ToolDescriptorModel.resolve(descriptor, instance, null, unknown, json));
        assertEquals("TOOL_PARAMETER_UNKNOWN", unknownParam.code());
    }

    @Test
    void builtinsComeFromTheRealFaceCensusAndOnlyRuntimeKnobs() {
        List<ToolDescriptorRegistry.Descriptor> builtins = ToolDescriptorRegistry.builtins(json);
        assertFalse(builtins.isEmpty());
        assertTrue(builtins.stream().allMatch(descriptor -> "RUNTIME".equals(descriptor.source())));
        assertTrue(builtins.stream().anyMatch(descriptor -> "read_file".equals(descriptor.id())));
        assertTrue(builtins.stream().anyMatch(descriptor -> "execute_command".equals(descriptor.id())));
        assertFalse(builtins.stream().anyMatch(descriptor -> "spawn_agent".equals(descriptor.id())));
        ToolDescriptorRegistry.Descriptor builtin = ToolDescriptorRegistry.builtin(json, "execute_command");
        assertNotNull(builtin);
        assertTrue(builtin.parameterSchema().contains("\"timeout\""));
        assertFalse(builtin.parameterSchema().contains("\"command\""));
    }

    private ToolDescriptorModel.DescriptorView descriptor(String defaults, String bounds) {
        return new ToolDescriptorModel.DescriptorView(
                "execute_command", "execute_command", "Run a foreground command.",
                "RUNTIME", json.readTree("{\"type\":\"object\",\"properties\":{"
                        + "\"timeout\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":30},"
                        + "\"format\":{\"type\":\"string\",\"enum\":[\"text\",\"markdown\"]}}}"),
                ToolDescriptorModel.values(json.readTree(defaults)),
                ToolDescriptorModel.bounds(json.readTree(bounds)),
                List.of("instance", "workspace", "session"),
                "action:exec", true, 1);
    }
}
