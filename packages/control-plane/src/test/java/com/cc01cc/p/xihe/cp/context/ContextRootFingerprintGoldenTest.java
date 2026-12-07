package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.chat.ContextFingerprintCalculator;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * task-2090 cross-language golden vector: root-scoped environment facts enter the existing memory
 * layer without changing the fingerprint layer order or canonical hash rules.
 */
class ContextRootFingerprintGoldenTest {

    static final String ROOT_FACTS_SHA256 =
            "9d2c97b68321b16c66d4771f86fc95001d7d31b7bf6b50a3fe8a486b06e834ab";

    @Test
    void rootFactsHashMatchesTheAgentGoldenVectorAndPreserveLayerOrder() {
        Map<String, Object> payload = rootPayload();
        assertEquals(ROOT_FACTS_SHA256, ContextFingerprintCalculator.hash(payload));

        ObjectNode document = ContextFingerprintCalculator.calculate(
                Map.of("memory", payload), null, 1);
        List<String> layers = new ArrayList<>();
        document.path("layers").properties().forEach(entry -> layers.add(entry.getKey()));
        assertEquals(ContextFingerprintCalculator.LAYER_ORDER, layers);
    }

    static Map<String, Object> rootPayload() {
        return Map.of(
                "workingRootId", "root-a",
                "roots", Map.of(
                        "root-a", Map.of(
                                "status", "ok",
                                "is_repository", true,
                                "branch", "main",
                                "head", "abc123",
                                "cwd", ".",
                                "platform", "windows",
                                "shell", "pwsh",
                                "source", "runtime_root_read"),
                        "root-b", Map.of(
                                "status", "unavailable",
                                "is_repository", false,
                                "branch", "",
                                "head", "",
                                "cwd", "sub",
                                "platform", "linux",
                                "shell", "xihe-shell",
                                "source", "unavailable")));
    }
}
