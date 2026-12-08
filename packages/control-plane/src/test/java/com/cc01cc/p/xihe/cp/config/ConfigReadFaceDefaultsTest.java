package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * task-167 (DSD-1519 R1): the merged read face answers the documented code defaults, and does so
 * without touching the execution face. The merge itself is pure, so this class needs no context;
 * {@link ConfigServiceTest} carries the one assertion that the execution resolver stays empty.
 */
@SpringBootTest
@ActiveProfiles("h2")
class ConfigReadFaceDefaultsTest {

    private static final String CONTEXT_POLICY_DEFAULTS =
        "{\"agentsMdMaxBytes\":32768,\"envMaxBytes\":4096,\"fingerprintEnabled\":true,"
            + "\"keepRecentMessages\":10,\"maxInputTokens\":128000,\"pruneWindowChars\":80000,"
            + "\"recoveryBand\":0.8,\"softThresholdPct\":0.7,\"summaryProvider\":\"rule\","
            + "\"summaryTimeoutMs\":15000}";

    @Test
    void anUnsetDomainAnswersTheDocumentedCodeDefaults() {
        assertEquals(Map.of("mode", "manual"),
            ConfigService.mergeReadFaceDefaults("approval-policy", Map.of()));
        assertEquals(Map.of("defaults", CONTEXT_POLICY_DEFAULTS),
            ConfigService.mergeReadFaceDefaults("model-config", Map.of()));
        assertEquals(Map.of("theme", "system", "language", "zh-CN", "memoryInjectionOptOut", "false"),
            ConfigService.mergeReadFaceDefaults("user-preference", Map.of()));
    }

    @Test
    void anExplicitRowWinsOverTheCodeDefault() {
        Map<String, String> merged = ConfigService.mergeReadFaceDefaults(
            "user-preference", Map.of("theme", "dark"));

        assertEquals("dark", merged.get("theme"));
        assertEquals("zh-CN", merged.get("language"), "the untouched key still falls back");
    }

    @Test
    void aBlankRowCountsAsAbsentSoClearingFallsBackToTheCodeDefault() {
        // Only the instance layer can delete a row: the user and workspace layers clear by writing
        // "", so a blank value must not pin the key to empty.
        Map<String, String> merged = ConfigService.mergeReadFaceDefaults(
            "approval-policy", Map.of("mode", "  "));

        assertEquals("manual", merged.get("mode"));
    }

    @Test
    void ragDefaultsFillDeclaredKeysWithoutMutatingTheInput() {
        Map<String, String> stored = new LinkedHashMap<>();
        stored.put("chunkSize", "1500");

        assertEquals(
            Map.of("chunkSize", "1500", "chunkOverlap", "200", "topK", "5", "minScore", "0"),
            ConfigService.mergeReadFaceDefaults("rag", stored),
            "rag declares chunkOverlap/topK/minScore, so the read face must answer them");
        assertEquals(Map.of("chunkSize", "1500"), stored, "the merge must not mutate the caller map");
        assertEquals(Map.of("defaultTimeoutSecs", "3600", "maxTimeoutSecs", "0"),
            ConfigService.mergeReadFaceDefaults("job-policy", Map.of()),
            "job-policy declares both timeout keys, so its read face must answer them");
        assertNull(ConfigService.mergeReadFaceDefaults("approval-policy", null));
    }

    @Test
    void nothingIsInventedForKeysWithoutARuntimeFallback() {
        assertEquals(Map.of("mode", "manual"),
            ConfigService.mergeReadFaceDefaults("approval-policy", Map.of()),
            "askActionClasses has no code default: the read face must not invent one");
    }
}
