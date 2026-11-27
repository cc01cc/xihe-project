package com.cc01cc.p.xihe.cp.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.ByteArrayResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderCatalogServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ProviderCatalogService catalog =
            new ProviderCatalogService(objectMapper, new ApiInputTypeService(objectMapper));

    @Test
    void loadsCuratedProviderDefinitions() throws IOException {
        // task-963: never a literal count — task-944 added `opencode-go` and the old 23 reddened this
        // test. The shipped document is the count SSOT, so the next catalog addition stays green here
        // while the loader is still proven to serve every declared entry and invent none.
        List<String> shipped = shippedProviderIds();
        assertTrue(shipped.size() > 0, "the shipped catalog must declare at least one provider");
        assertEquals(shipped.size(), catalog.list().size(),
                "catalog.list() must serve every provider declared in provider-catalog/providers.json");
        assertEquals(new HashSet<>(shipped), catalog.providerIds(),
                "the catalog must expose exactly the ids the shipped document declares");
        assertEquals("deepseek", catalog.require("deepseek").path("id").asText());
        assertEquals("native-litellm", catalog.adapter("deepseek"));
        assertEquals("https://api.deepseek.com/v1", catalog.defaultBaseUrl("deepseek"));
        assertEquals("openai-chat-completions", catalog.defaultApiType("deepseek").apiTypeId());
        assertEquals("chat", catalog.defaultApiType("deepseek").operation());
        assertEquals("anthropic-messages", catalog.defaultApiType("anthropic").apiTypeId());
        // A1 用户裁定（2026-11-06，BL-206）：默认改指向 tools=true 的契约，否则新连接开局就没有工具调用。
        assertEquals("openai-chat-completions", catalog.defaultApiType("xiaomi").apiTypeId());
        assertEquals("chat", catalog.defaultApiType("xiaomi").operation());
    }

    @Test
    void rejectsUnknownProvider() {
        assertThrows(IllegalArgumentException.class, () -> catalog.require("not-a-provider"));
    }

    @Test
    void xiaomiSupportsBothChatCompletionsAndResponsesContracts() {
        // PLAN-0548 / BL-116: MiMo serves both POST /v1/chat/completions and POST /v1/responses
        // (probed 2026-10-24; /v1/messages is 404). Both contracts stay supported; the DEFAULT moved
        // to openai-chat-completions by A1 (2026-11-06, BL-206) because openai-responses@1 declares
        // capability.tools=false, and a default must not ship a tool-less endpoint.
        assertEquals(2, catalog.require("xiaomi").path("supportedApiTypes").size());
        assertEquals("openai-chat-completions", catalog.defaultApiType("xiaomi").apiTypeId());
        assertEquals("openai-chat-completions", catalog.supportedPair("xiaomi", "openai-chat-completions", 1)
                .path("apiTypeId").asText());
        assertEquals("openai-responses", catalog.supportedPair("xiaomi", "openai-responses", 1)
                .path("apiTypeId").asText());
        assertEquals("https://api.xiaomimimo.com/v1", catalog.defaultBaseUrl("xiaomi"));
        assertThrows(IllegalArgumentException.class,
                () -> catalog.supportedPair("xiaomi", "anthropic-messages", 1));
    }

    @Test
    void supportedPairOverridesDefaultsWithoutChangingProviderFallback() {
        var definition = (com.fasterxml.jackson.databind.node.ObjectNode) catalog.require("deepseek");
        var type = catalog.defaultApiType("deepseek");
        assertEquals(definition.path("modelDiscovery").asText(),
                catalog.supportedPair("deepseek", type.apiTypeId(), type.version()).path("modelDiscovery").asText());
        var pair = (com.fasterxml.jackson.databind.node.ObjectNode) definition.path("supportedApiTypes").get(0);
        pair.put("defaultBaseUrl", "https://pair.example/v1");
        pair.put("modelDiscovery", "manual");
        assertEquals("https://pair.example/v1", catalog.defaultBaseUrl("deepseek"));
        assertEquals("manual",
                catalog.supportedPair("deepseek", type.apiTypeId(), type.version()).path("modelDiscovery").asText());
        assertEquals("https://api.deepseek.com/v1", definition.path("defaultBaseUrl").asText());
        pair.putNull("defaultBaseUrl");
        org.junit.jupiter.api.Assertions.assertNull(catalog.defaultBaseUrl("deepseek"));
        assertThrows(IllegalArgumentException.class,
                () -> catalog.supportedPair("deepseek", "anthropic-messages", 1));
    }

    // PLAN-0591 T1.2/T1.3: capability data, test-only resource seam and gate inputs.
    private ProviderCatalogService catalogWith(String json) {
        return new ProviderCatalogService(objectMapper, new ApiInputTypeService(objectMapper),
                new ByteArrayResource(json.getBytes(StandardCharsets.UTF_8)));
    }

    /** The shipped document is the only count SSOT; a literal number is what task-963 removes. */
    private List<String> shippedProviderIds() throws IOException {
        try (var in = new ClassPathResource("provider-catalog/providers.json").getInputStream()) {
            JsonNode root = objectMapper.readTree(in);
            assertTrue(root.isArray(), "provider-catalog/providers.json must be a JSON array");
            List<String> ids = new ArrayList<>();
            root.forEach(entry -> ids.add(entry.path("id").asText()));
            return ids;
        }
    }

    private static final String PROVIDER_HEAD =
            "[{\"id\":\"p\",\"supportedApiTypes\":[";

    private static final String PROVIDER_TAIL =
            "],\"defaultApiType\":{\"apiTypeId\":\"openai-chat-completions\",\"version\":1},"
                    + "\"credential\":{\"type\":\"api-key\",\"required\":true},\"supports\":{\"tools\":true}}]";

    @Test
    void xiaomiCapabilityIsPerApiTypeAndRolledUp() {
        // PLAN-0591 T4.3 (decision C): capability.tools is the single decision source (per
        // apiType); provider-level supports.tools is an any-route rollup and
        // supports.toolsPartial is `any && !all`.
        // task-1204 (2026-11-27): xiaomi/openai-responses@1 flipped to true after a real
        // capture (HTTP 200 + function_call from api.xiaomimimo.com) ⇒ xiaomi is all-true and
        // toolsPartial is now false. The mixed-state semantics stay pinned below on `openai`
        // (chat-completions true + responses false). Evidence:
        // internal/A03-xihe/evidence/2026-11-26-responses-tools-evidence/ and the pointer row
        // in provider-catalog/README.md.
        assertTrue(catalog.toolsSupported("xiaomi", "openai-responses", 1));
        assertTrue(catalog.toolsSupported("xiaomi", "openai-chat-completions", 1));
        var supports = catalog.require("xiaomi").path("supports");
        assertTrue(supports.path("tools").asBoolean());
        assertFalse(supports.path("toolsPartial").asBoolean());
        assertTrue(catalog.toolsSupported("openai", "openai-chat-completions", 1));
        assertFalse(catalog.toolsSupported("openai", "openai-responses", 1));
        var openaiSupports = catalog.require("openai").path("supports");
        assertTrue(openaiSupports.path("tools").asBoolean());
        assertTrue(openaiSupports.path("toolsPartial").asBoolean());
        assertFalse(catalog.toolsSupported("dashscope-qwen", "dashscope-multimodal-embedding", 1));
    }

    @Test
    void visionCapabilityIsPerApiTypeAndRolledUp() {
        // PLAN-0605: `capability.vision` mirrors the tools semantics. Only the verified
        // dashscope-qwen chat pair is true; the embedding pair and xiaomi stay false, and
        // the provider rollup exposes the mixed state through `supports.visionPartial`.
        assertTrue(catalog.visionSupported("dashscope-qwen", "openai-chat-completions", 1));
        assertFalse(catalog.visionSupported("dashscope-qwen", "dashscope-multimodal-embedding", 1));
        assertFalse(catalog.visionSupported("xiaomi", "openai-responses", 1));
        assertFalse(catalog.visionSupported("xiaomi", "openai-chat-completions", 1));
        var dashSupports = catalog.require("dashscope-qwen").path("supports");
        assertTrue(dashSupports.path("vision").asBoolean());
        assertTrue(dashSupports.path("visionPartial").asBoolean());
        // Declared-but-unverified providers keep the rollup but no per-type permission.
        var openai = catalog.require("openai");
        assertTrue(openai.path("supports").path("vision").asBoolean());
        assertFalse(openai.path("supportedApiTypes").get(0).path("capability").path("vision").asBoolean());
    }

    @Test
    void missingVisionCapabilityLoadsWithUnsupportedDefault() {
        var service = catalogWith(PROVIDER_HEAD
                + "{\"apiTypeId\":\"openai-chat-completions\",\"version\":1,\"capability\":{\"tools\":true}}"
                + PROVIDER_TAIL);
        assertFalse(service.visionSupported("p", "openai-chat-completions", 1));
    }

    @Test
    void nonBooleanVisionCapabilityFailsFast() {
        assertThrows(IllegalStateException.class, () -> catalogWith(PROVIDER_HEAD
                + "{\"apiTypeId\":\"openai-chat-completions\",\"version\":1,"
                + "\"capability\":{\"tools\":true,\"vision\":\"yes\"}}"
                + PROVIDER_TAIL));
    }

    @Test
    void visionPartialDisagreementFailsFastWhenAllDeclared() {
        assertThrows(IllegalStateException.class, () -> catalogWith(PROVIDER_HEAD
                + "{\"apiTypeId\":\"openai-chat-completions\",\"version\":1,"
                + "\"capability\":{\"tools\":true,\"vision\":false}}"
                + "],\"defaultApiType\":{\"apiTypeId\":\"openai-chat-completions\",\"version\":1},"
                + "\"credential\":{\"type\":\"api-key\",\"required\":true},"
                + "\"supports\":{\"tools\":true,\"visionPartial\":true}}]"));
    }

    @Test
    void missingCapabilityLoadsWithUnsupportedDefault() {
        var service = catalogWith(PROVIDER_HEAD
                + "{\"apiTypeId\":\"openai-chat-completions\",\"version\":1}" + PROVIDER_TAIL);
        assertFalse(service.toolsSupported("p", "openai-chat-completions", 1));
    }

    @Test
    void partiallyDeclaredCapabilitySkipsAggregateCheckAndLoads() {
        var service = catalogWith(PROVIDER_HEAD
                + "{\"apiTypeId\":\"openai-chat-completions\",\"version\":1,\"capability\":{\"tools\":true}},"
                + "{\"apiTypeId\":\"dashscope-multimodal-embedding\",\"version\":1}" + PROVIDER_TAIL);
        assertTrue(service.toolsSupported("p", "openai-chat-completions", 1));
        assertFalse(service.toolsSupported("p", "dashscope-multimodal-embedding", 1));
    }

    @Test
    void nonBooleanCapabilityFailsFast() {
        assertThrows(IllegalStateException.class, () -> catalogWith(PROVIDER_HEAD
                + "{\"apiTypeId\":\"openai-chat-completions\",\"version\":1,\"capability\":{\"tools\":\"yes\"}}"
                + PROVIDER_TAIL));
    }

    @Test
    void disagreesWithRollupFailsFastWhenAllDeclared() {
        assertThrows(IllegalStateException.class, () -> catalogWith(PROVIDER_HEAD
                + "{\"apiTypeId\":\"openai-chat-completions\",\"version\":1,\"capability\":{\"tools\":false}}"
                + PROVIDER_TAIL));
    }
}
