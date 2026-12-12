package com.cc01cc.p.xihe.cp.chat;

import tools.jackson.databind.JsonNode;
import java.util.Map;

final class ChatRunRagContextReader {
    private ChatRunRagContextReader() {
    }
    static ChatRunRagContextService.RagContext resolve(
            ChatRunRagContextService retrieve, ChatRunReadService runs, JsonNode frozen,
            String runId, String userId, String workspaceId, String query, JsonNode templateSnapshot) {
        if (frozen != null && frozen.isObject()) {
            return ChatRunRagContextService.RagContext.fromSnapshot(frozen, workspaceId);
        }
        var retrieved = retrieve.retrieve(runId, userId, workspaceId, query, templateSnapshot);
        if (retrieved.isEmpty()) {
            return null;
        }
        ChatRunRagContextService.RagContext context = retrieved.get();
        runs.freezeRagContext(runId, context);
        return context;
    }
    static void apply(Map<String, Object> request, ChatRunRagContextService.RagContext context) {
        if (context == null) {
            return;
        }
        request.put("rag_context", context.text());
        request.put("ragContext", context.metadata());
    }
}
