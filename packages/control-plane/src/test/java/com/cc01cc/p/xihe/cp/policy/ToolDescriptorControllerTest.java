package com.cc01cc.p.xihe.cp.policy;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2234: the resource view must publish the same catalog fields as {@code tools/list}
 * instead of forcing the UI to guess a namespace and risk from the issued id.
 */
class ToolDescriptorControllerTest {

    private final ObjectMapper json = new ObjectMapper();
    private final ToolDescriptorService service = new ToolDescriptorService(
            null, null, json, null, null);
    private final ToolDescriptorController controller = new ToolDescriptorController(service, json);

    @Test
    void builtinRuntimeViewCarriesTheCoreCatalog() {
        ToolDescriptorModel.ResolvedTool resolved = resolved(
                "read_file", "RUNTIME", "Read file content from the workspace.");

        Map<String, Object> view = controller.view(resolved);

        assertEquals("core", view.get("namespace"));
        assertEquals("eager", view.get("loading"));
        assertEquals(Boolean.FALSE, view.get("alwaysLoad"));
        assertEquals("low", view.get("risk"));
        assertEquals(Map.of("en", "read_file", "zh", "读取文件"),
                view.get("displayNameI18n"));
        Map<?, ?> description = (Map<?, ?>) view.get("descriptionI18n");
        assertNotNull(description);
        assertEquals("读取工作区文件内容。", description.get("zh"));
    }

    @Test
    void builtinWriteViewUsesTheFaceRegistryRisk() {
        ToolDescriptorModel.ResolvedTool resolved = resolved(
                "execute_command", "RUNTIME", "Run a foreground command.");

        Map<String, Object> view = controller.view(resolved);

        assertEquals("core", view.get("namespace"));
        assertEquals("high", view.get("risk"));
        assertEquals("执行命令", ((Map<?, ?>) view.get("displayNameI18n")).get("zh"));
    }

    @Test
    void mcpAliasKeepsItsIssuedNamespaceAndUnknownRiskFailsHigh() {
        ToolDescriptorModel.ResolvedTool resolved = resolved(
                "github__create_issue", "MCP", "Create an issue.");

        Map<String, Object> view = controller.view(resolved);

        assertEquals("mcp:__descriptor_mcp__:github", view.get("namespace"));
        assertEquals("high", view.get("risk"));
        assertTrue(((Map<?, ?>) view.get("descriptionI18n")).get("en").toString().contains("Create"));
    }

    private static ToolDescriptorModel.ResolvedTool resolved(
            String id, String source, String description) {
        ToolDescriptorModel.DescriptorView descriptor = new ToolDescriptorModel.DescriptorView(
                id, id, description, source, null, Map.of(), Map.of(), List.of(),
                "action:read", true, 1);
        return new ToolDescriptorModel.ResolvedTool(descriptor, Map.of(), List.of());
    }
}
