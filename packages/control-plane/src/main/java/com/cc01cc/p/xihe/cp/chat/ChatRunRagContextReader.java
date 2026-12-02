package com.cc01cc.p.xihe.cp.chat;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

/**
 * task-1731: freezes the Run's CP-retrieved RAG context once and reuses it thereafter.
 */
final class ChatRunRagContextReader {

    private ChatRunRagContextReader() {
    }

    /**
     * Returns the frozen context when present; otherwise retrieves once and freezes it.
     * Empty only when the Run's request template has no RAG slot.
     */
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

    /** Adds the two wire fields for an already resolved context; no-op when absent. */
    static void apply(Map<String, Object> request, ChatRunRagContextService.RagContext context) {
        if (context == null) {
            return;
        }
        request.put("rag_context", context.text());
        request.put("ragContext", context.metadata());
    }
}
