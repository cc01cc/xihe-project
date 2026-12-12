package com.cc01cc.p.xihe.cp.context.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.List;

final class ContextProjectionPruneSupport {

    private static final Logger logger = LoggerFactory.getLogger(ContextProjectionPruneSupport.class);
    private final ObjectMapper objectMapper;
    private final ContextProjectionToolMasker toolMasker;

    ContextProjectionPruneSupport(ObjectMapper objectMapper, ContextProjectionToolMasker toolMasker) {
        this.objectMapper = objectMapper;
        this.toolMasker = toolMasker;
    }

    /**
     * Apply prune tombstones in place. Matching tool messages are replaced with
     * the placeholder so replay or a changed window constant cannot resurrect the
     * original content. Tombstones target sequence/call-id occurrence pairs.
     */
    void applyPrune(ObjectNode context, ObjectNode payload, ContextProjectionToolMasker.ReplayState replay) {
        if (!payload.has("tombstones") || !payload.get("tombstones").isArray()) {
            return;
        }
        ArrayNode messages = (ArrayNode) context.get("messages");
        if (messages == null || messages.isEmpty()) {
            return;
        }
        java.util.List<JsonNode> preciseTargets = new java.util.ArrayList<>();
        for (var tombstone : payload.get("tombstones")) {
            long sequence = tombstone.path("sequence").asLong(0L);
            String callId = tombstone.path("tool_call_id").asText("");
            if (sequence > 0L || !callId.isBlank()) {
                preciseTargets.add(tombstone);
            }
        }
        if (preciseTargets.isEmpty()) {
            return;
        }
        // A precise target inside a run's replaced set makes that run's
        // native carrier irreversibly pruned: the run must never resurrect later.
        for (var entry : replay.runMessages.entrySet()) {
            if (entry.getValue().stream()
                    .anyMatch(node -> matchesPrecise(node, preciseTargets, replay))) {
                replay.blockedRuns.add(entry.getKey());
            }
        }
        int replaced = 0;
        for (int i = 0; i < messages.size(); i++) {
            var node = messages.get(i);
            if (!node.isObject()) {
                continue;
            }
            boolean carrierNode = node.has("nativeRecords");
            if (!matchesPrecise(node, preciseTargets, replay)) {
                continue;
            }
            String runId = replay.runOfMessage.get(node);
            if (runId != null) {
                replay.blockedRuns.add(runId);
            }
            if (carrierNode) {
                messages.remove(i--);
                replaced++;
                continue;
            }
            if (!"tool".equals(node.path("role").asText(""))) {
                // Precise targeting may name a non-tool fact.
                messages.remove(i--);
                replaced++;
                continue;
            }
            String content = node.path("content").asText("");
            // Already a placeholder — leave it.
            if (content.isBlank() || content.startsWith("[old tool result")) {
                continue;
            }
            ((ObjectNode) node).put("content", "[old tool result cleared]");
            ((ObjectNode) node).put("pruned", true);
            replaced++;
        }
        if (replaced > 0) {
            logger.info("Applied prune tombstones: replaced={} targets={}",
                    replaced, preciseTargets.size());
        }
    }

    /**
     * Sequence identifies an occurrence; an optional call id must agree. Only a
     * target without a sequence falls back to the call id.
     */
    static boolean matchesPrecise(JsonNode node, java.util.List<JsonNode> targets, ContextProjectionToolMasker.ReplayState replay) {
        return matchesOccurrence(node, targets)
                || replay.carrierOccurrences.getOrDefault(node, List.of()).stream()
                .anyMatch(occurrence -> matchesOccurrence(occurrence, targets));
    }

    static boolean matchesOccurrence(JsonNode node, java.util.List<JsonNode> targets) {
        long sequence = node.path("sequence").asLong(0L);
        String callId = node.path("tool_call_id").asText("");
        for (JsonNode target : targets) {
            long targetSequence = target.path("sequence").asLong(0L);
            String targetCallId = target.path("tool_call_id").asText("");
            if (targetSequence > 0L) {
                if (sequence == targetSequence && (targetCallId.isBlank() || targetCallId.equals(callId))) {
                    return true;
                }
            } else if (!targetCallId.isBlank() && targetCallId.equals(callId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Numbers round-trip as IntNode when they fit: writing the smallest node
     * type keeps live projections equal to re-projected (stored) ones.
     */
    static void putSequence(ObjectNode message, long sequence) {
        if (sequence <= Integer.MAX_VALUE) {
            message.put("sequence", (int) sequence);
        } else {
            message.put("sequence", sequence);
        }
    }

    static String sha256Hex(String data) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Compaction writes SUM only. The summary lives in
     * {@code epoch.system_messages} + {@code summary_hash}; {@code messages} is
     * truncated to the keep-recent tail and never receives the summary (writing
     * it in both places would risk the pair fuse, duplicate injection and order
     * drift). L1 and sources are preserved.
     */
    void applyCompaction(ObjectNode context, ObjectNode payload) {
        if (payload.has("summary")) {
            ArrayNode messages = (ArrayNode) context.get("messages");
            if (messages != null) {
                int size = messages.size();
                int keepFrom = Math.max(0, size - ContextService.KEEP_RECENT_MESSAGES);
                // Pair-preserving fuse, same rule as the Agent's
                // _align_truncation_start: the keep-recent window must never begin
                // on a tool result whose declaration was cut — walk the cut point
                // back over leading tool results so declaration and results stay
                // in the window together. Walk-back may push the kept count past
                // KEEP_RECENT_MESSAGES by the declaration side.
                while (keepFrom > 0 && ContextProjectionToolMasker.isToolResult(messages.get(keepFrom))) {
                    keepFrom--;
                }
                ArrayNode kept = objectMapper.createArrayNode();
                for (int i = keepFrom; i < size; i++) {
                    kept.add(messages.get(i));
                }
                context.set("messages", kept);
            }
        }
        // Compaction writes SUM only and must not wipe L1 (source_hash / l1_*).
        ObjectNode epoch = (ObjectNode) context.get("epoch");
        if (epoch == null) {
            epoch = objectMapper.createObjectNode();
            epoch.put("epoch_id", "");
            epoch.put("source_hash", "");
            epoch.put("summary_hash", "");
            epoch.set("system_messages", objectMapper.createArrayNode());
            epoch.set("l1_sources", objectMapper.createArrayNode());
            epoch.put("l1_rendered", "");
            epoch.set("sources", objectMapper.createArrayNode());
            context.set("epoch", epoch);
        }
        String epochId = payload.path("contextEpoch").asText("");
        if (!epochId.isBlank()) {
            epoch.put("epoch_id", epochId);
        }
        epoch.put("summary_hash", payload.path("summaryHash").asText(""));
        ArrayNode systemMessages = (ArrayNode) epoch.get("system_messages");
        if (systemMessages == null) {
            systemMessages = objectMapper.createArrayNode();
            epoch.set("system_messages", systemMessages);
        }
        systemMessages.removeAll();
        systemMessages.add("Conversation summary of compacted history:");
        systemMessages.add(payload.path("summary").asText(""));
    }

}
