package com.cc01cc.p.xihe.cp.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Reads the frozen request-template snapshot for the RAG data slot.
 *
 * <p>The slot is a scalar template expression, not a provider capability. This
 * check is pure and uses no Spring bean, so RAG can own it without importing
 * the provider validator.</p>
 */
public final class RagRequestedContext {

    private static final ObjectMapper JSON = new ObjectMapper();

    private RagRequestedContext() {
    }

    public static boolean requested(JsonNode snapshot) {
        if (snapshot == null || snapshot.isNull() || snapshot.isMissingNode()) {
            return false;
        }
        String source = snapshot.path("template").path("bodySource").asText("");
        if (source.isBlank()) {
            return false;
        }
        try {
            return usesRagSlot(JSON.readTree(source));
        } catch (java.io.IOException invalid) {
            throw new IllegalArgumentException("Invalid admission template JSON", invalid);
        }
    }

    private static boolean usesRagSlot(JsonNode node) {
        if (node.isTextual()) {
            String text = node.asText();
            return text.contains("${xh.rag_context}") && !text.contains("$${xh.rag_context}");
        }
        if (node.isObject()) {
            for (JsonNode child : node) {
                if (usesRagSlot(child)) {
                    return true;
                }
            }
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                if (usesRagSlot(child)) {
                    return true;
                }
            }
        }
        return false;
    }
}
