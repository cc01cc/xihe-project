package com.cc01cc.p.xihe.cp.mcp.proxy;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolCatalogMetadataTest {

    @Test
    void enrichCarriesNamespaceLoadingRiskAndBilingualFields() {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", "read_file");
        tool.put("description", "Read a workspace file.");
        tool.put("inputSchema", Map.of("type", "object", "properties", Map.of()));

        Map<String, Object> enriched = ToolCatalogMetadata.enrich(tool, "__system__");
        Map<String, Object> catalog = ToolCatalogMetadata.metadataOf(enriched);

        assertEquals("core", catalog.get("namespace"));
        assertEquals("eager", catalog.get("loading"));
        assertEquals(Boolean.FALSE, catalog.get("alwaysLoad"));
        assertEquals("low", catalog.get("risk"));
        assertEquals("读取文件", ((Map<?, ?>) catalog.get("displayName")).get("zh"));
        assertEquals("Read a workspace file.",
                ((Map<?, ?>) catalog.get("description")).get("en"));
        assertFalse(ToolCatalogMetadata.isDeferred(enriched));
    }

    @Test
    void aDeferredMcpToolIsNotInTheFirstSchema() {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", "third_party_search");
        tool.put("description", "Search the vendor index.");
        tool.put("inputSchema", Map.of("type", "object", "properties", Map.of()));

        Map<String, Object> enriched = ToolCatalogMetadata.enrich(tool, "server-a");
        assertEquals("mcp:server-a", ToolCatalogMetadata.metadataOf(enriched).get("namespace"));
        assertEquals("deferred", ToolCatalogMetadata.metadataOf(enriched).get("loading"));
        assertTrue(ToolCatalogMetadata.isDeferred(enriched));
        assertEquals(List.of(), ToolCatalogMetadata.declaredOnly(List.of(enriched)));
    }

    @Test
    void alwaysLoadMediaNamespaceIsEagerEvenForAnUnknownTool() {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", "video_render");
        tool.put("description", "Render a clip.");
        tool.put("inputSchema", Map.of("type", "object"));

        Map<String, Object> enriched = ToolCatalogMetadata.enrich(tool, "media");
        Map<String, Object> catalog = ToolCatalogMetadata.metadataOf(enriched);
        assertEquals("mcp:media", catalog.get("namespace"));
        assertEquals("eager", catalog.get("loading"));
        assertEquals(Boolean.TRUE, catalog.get("alwaysLoad"));
        assertEquals(List.of(enriched), ToolCatalogMetadata.declaredOnly(List.of(enriched)));
    }

    @Test
    void actionLabelReusesCatalogNamesAndKeepsUnknownToolsStable() {
        assertEquals("写入文件", ToolCatalogMetadata.actionLabel("write_file"));
        assertEquals("派生 Agent", ToolCatalogMetadata.actionLabel("spawn_agent"));
        assertEquals("执行工具 third_party_tool",
                ToolCatalogMetadata.actionLabel("third_party_tool"));
        assertEquals("执行工具", ToolCatalogMetadata.actionLabel(""));
    }

    @Test
    void catalogReadingFitsTheTokenBudgetForAFullWorkspace() {
        ObjectMapper json = new ObjectMapper();
        List<Map<String, Object>> tools = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", "deferred_tool_" + i);
            tool.put("description", "A deferred vendor tool with an ordinary schema.");
            tool.put("inputSchema", Map.of(
                    "type", "object",
                    "properties", Map.of("query", Map.of("type", "string"))));
            tools.add(ToolCatalogMetadata.enrich(tool, "vendor"));
        }
        ToolCatalogMetadata.Reading reading = ToolCatalogMetadata.measure(tools, json);

        assertNotNull(reading);
        assertEquals(60, reading.total());
        assertEquals(0, reading.eager());
        assertEquals(60, reading.deferred());
        assertTrue(reading.declaredTokens() < reading.allTokens() / 10,
                "the declared face must be the two bridge entries, not 60 tool schemas");
    }
}
