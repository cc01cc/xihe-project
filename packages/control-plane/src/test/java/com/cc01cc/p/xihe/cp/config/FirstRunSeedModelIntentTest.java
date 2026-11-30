package com.cc01cc.p.xihe.cp.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-18 J4 (gap B): the first-run subjects' model intent is resolved from what the provider catalog
 * declares, and an entry that declares nothing yields the "待绑定" intent instead of a literal name.
 *
 * <p>The synthetic entries below pin the reader itself: a catalog entry that declares a
 * {@code defaultModel} must bind it without code changes, and an entry that declares nothing must
 * still answer "待绑定" instead of inventing a name.</p>
 */
class FirstRunSeedModelIntentTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void shippedDeepseekEntryResolvesToFlashByDefault() throws Exception {
        JsonNode deepseek;
        try (InputStream catalog = getClass().getResourceAsStream("/provider-catalog/providers.json")) {
            assertTrue(catalog != null, "the shipped provider catalog must be on the test classpath");
            deepseek = java.util.stream.StreamSupport
                    .stream(mapper.readTree(catalog).spliterator(), false)
                    .filter(entry -> "deepseek".equals(entry.path("id").asText()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("deepseek must be in the shipped catalog"));
        }

        assertEquals("deepseek-flash", deepseek.path("defaultModel").asText());
        assertEquals("deepseek-flash",
                FirstRunSeedModelIntent.resolve("deepseek", deepseek).model(),
                "first-run seeding must use the catalog's machine-readable default");
    }

    @Test
    void theShippedCatalogDeclaresNoModelIdsForOllama() throws Exception {
        JsonNode ollama = mapper.readTree("""
                {"id":"ollama","modelDiscovery":"remote-models",
                 "supportedApiTypes":[{"apiTypeId":"openai-chat-completions","version":1}]}
                """);

        assertTrue(FirstRunSeedModelIntent.modelIds(ollama).isEmpty(),
                "ollama's real entry carries no model ids, so nothing is resolvable at first run");
        FirstRunSeedModelIntent.Intent intent = FirstRunSeedModelIntent.resolve("ollama", ollama);
        assertTrue(intent.pendingBinding(), "the honest answer is 待绑定");
        assertNull(intent.provider(), "provider stays empty so the API stays valid (both-or-neither)");
        assertNull(intent.model());
    }

    @Test
    void readsModelIdsFromEveryPositionTheCatalogMayUse() throws Exception {
        JsonNode entry = mapper.readTree("""
                {"id":"vendor",
                 "models":["b-model",{"id":"a-model"},{"model":"c-model"},{"name":"d-model"}],
                 "defaultModel":"e-model",
                 "supportedApiTypes":[{"apiTypeId":"x","version":1,"models":["f-model"]}]}
                """);

        assertEquals(List.of("e-model", "b-model", "a-model", "c-model", "d-model", "f-model"),
                List.copyOf(FirstRunSeedModelIntent.modelIds(entry)),
                "defaultModel wins first, then models[] keeps declaration order");
    }

    @Test
    void picksTheFirstDeclaredIdWhenNoDefaultModelExists() throws Exception {
        JsonNode entry = mapper.readTree("{\"models\":[\"zeta:7b\",\"alpha:1b\"]}");

        FirstRunSeedModelIntent.Intent intent = FirstRunSeedModelIntent.resolve("vendor", entry);

        assertTrue(!intent.pendingBinding());
        assertEquals("vendor", intent.provider());
        assertEquals("zeta:7b", intent.model(), "declaration order wins; no alphabetical re-ordering");
    }

    @Test
    void defaultModelWinsOverTheModelsArrayAndKeepsTheProvider() throws Exception {
        JsonNode entry = mapper.readTree(
                "{\"models\":[\"zeta:7b\",\"alpha:1b\"],\"defaultModel\":\"flash\"}");

        FirstRunSeedModelIntent.Intent intent = FirstRunSeedModelIntent.resolve("vendor", entry);

        assertEquals("vendor", intent.provider());
        assertEquals("flash", intent.model(), "the catalog's explicit default is the first choice");
    }

    @Test
    void aBlankOrMissingEntryIsPendingRatherThanAProviderWithoutAModel() throws Exception {
        assertTrue(FirstRunSeedModelIntent.resolve("  ", mapper.readTree("{}")).pendingBinding());
        assertTrue(FirstRunSeedModelIntent.resolve(null, mapper.readTree("{\"models\":[\"m\"]}"))
                .pendingBinding());
        assertTrue(FirstRunSeedModelIntent.resolve("vendor", null).pendingBinding());
    }
}
