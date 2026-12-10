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

    void applyPrune(ObjectNode context, ObjectNode payload, ContextProjectionToolMasker.ReplayState replay) {
        if (!payload.has("tombstones") || !payload.get("tombstones").isArray()) {
            return;
        }
        ArrayNode messages = (ArrayNode) context.get("messages");
        if (messages == null || messages.isEmpty()) {
            return;
        }
        java.util.List<JsonNode> preciseTargets = new java.util.ArrayList<>();
        java.util.Set<String> legacyHashes = new java.util.HashSet<>();
        for (var tombstone : payload.get("tombstones")) {
            long sequence = tombstone.path("sequence").asLong(0L);
            String callId = tombstone.path("tool_call_id").asText("");
            if (sequence > 0L || !callId.isBlank()) {
                preciseTargets.add(tombstone);
            }
            String hash = tombstone.path("content_hash").asText("");
            if (!hash.isBlank()) {
                legacyHashes.add(hash);
            }
        }
        boolean precise = !preciseTargets.isEmpty();
        if (precise) {
            // A precise target inside a run's replaced set makes that run's
            // native carrier irreversibly pruned, matching the hash path's
            // pruned-marker rule: the run must never resurrect later.
            for (var entry : replay.runMessages.entrySet()) {
                if (entry.getValue().stream()
                        .anyMatch(node -> matchesPrecise(node, preciseTargets, replay))) {
                    replay.blockedRuns.add(entry.getKey());
                }
            }
        } else if (legacyHashes.isEmpty()) {
            return;
        }
        int replaced = 0;
        for (int i = 0; i < messages.size(); i++) {
            var node = messages.get(i);
            if (!node.isObject()) {
                continue;
            }
            boolean carrierNode = node.has("nativeRecords");
            if (!precise && !carrierNode && !"tool".equals(node.path("role").asText(""))) {
                continue;
            }
            boolean hit = precise
                    ? matchesPrecise(node, preciseTargets, replay)
                    : matchesLegacy(node, legacyHashes, replay);
            if (!hit) {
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
                // Precise targeting may name a non-tool fact; the legacy hash
                // path only ever matched tool results.
                if (precise) {
                    messages.remove(i--);
                    replaced++;
                }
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
            logger.info("Applied prune tombstones: replaced={} precise={} targets={} legacyHashes={}",
                    replaced, precise, preciseTargets.size(), legacyHashes.size());
        }
    }

    /**
     * PLAN-0416 T2.2: sequence identifies an occurrence; an optional call id
     * must agree. Only a target without sequence falls back to call id.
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

    /**
     * Legacy tombstones (written before PLAN-0416) carry only content hashes;
     * they stay replayable but are never produced by new prune writes.
     */
    static boolean matchesLegacy(JsonNode node, java.util.Set<String> legacyHashes, ContextProjectionToolMasker.ReplayState replay) {
        java.util.Set<String> hashes = new java.util.HashSet<>(
                replay.carrierHashes.getOrDefault(node, java.util.Set.of()));
        hashes.add(sha256Hex(node.path("content").asText("")));
        return hashes.stream().anyMatch(legacyHashes::contains);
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
     * PLAN-0341 T1.4 (V4): compaction writes SUM only. The summary lives in
     * {@code epoch.system_messages} + {@code summary_hash}; {@code messages}
     * is truncated to the keep-recent tail and never receives the summary
     * (the old double-write put it at risk of the 20-item fuse, duplicate
     * injection, and order drift). L1 / sources are preserved (PLAN-0340).
     */
    void applyCompaction(ObjectNode context, ObjectNode payload) {
        if (payload.has("summary")) {
            ArrayNode messages = (ArrayNode) context.get("messages");
            if (messages != null) {
                int size = messages.size();
                int keepFrom = Math.max(0, size - ContextService.KEEP_RECENT_MESSAGES);
                // PLAN-0381 T3.1 / m3-contract §2.1 pair-preserving fuse (same
                // rule as Agent _align_truncation_start): the keep-recent window
                // must never begin on a tool result whose declaration was cut —
                // walk the cut point back over leading tool results so the
                // declaration and its results stay in the window together.
                // Walk-back may push kept past KEEP_RECENT_MESSAGES by the
                // walked-back declaration side (registered in contract §6).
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
        // PLAN-0340: compaction writes SUM only; must not wipe L1 (source_hash / l1_*).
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
