package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.context.repository.EventStoreRepository;
import com.cc01cc.p.xihe.cp.context.service.ContextProjectionService;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import tools.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import static org.assertj.core.api.Assertions.assertThat;

abstract class ContextProjectionServiceTestBase extends AbstractH2Test {
    static final String TEST_SESSION_A = "aaaaaaa1-0000-0000-0000-000000000000";

    static final String TEST_SESSION_B = "aaaaaaa2-0000-0000-0000-000000000000";

    static final String TEST_WS = "aaaaaaa3-0000-0000-0000-000000000000";

    static final String TEST_USER = "aaaaaaa4-0000-0000-0000-000000000000";

    @Autowired
    ContextService contextService;

    @Autowired
    EventStoreService eventStoreService;

    @Autowired
    ContextProjectionService projectionService;

    @Autowired
    EventStoreRepository eventStoreRepository;

    static String sha256HexForTest(String value) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static void assertNoOrphanToolResults(JsonNode messages) {
        java.util.Set<String> declared = new java.util.HashSet<>();
        for (JsonNode message : messages) {
            if (!"ai".equals(message.path("role").asText(""))) {
                continue;
            }
            JsonNode toolCalls = message.get("tool_calls");
            if (toolCalls == null || !toolCalls.isArray()) {
                continue;
            }
            for (JsonNode toolCall : toolCalls) {
                String id = toolCall.path("call_id").asText("");
                if (!id.isBlank()) {
                    declared.add(id);
                }
            }
        }
        for (JsonNode message : messages) {
            if (!"tool".equals(message.path("role").asText(""))) {
                continue;
            }
            String id = message.path("tool_call_id").asText("");
            if (id.isBlank()) {
                continue;
            }
            assertThat(declared).as("tool result %s has no declaration in the window", id).contains(id);
        }
    }
}
