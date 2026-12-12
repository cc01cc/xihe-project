package com.cc01cc.p.xihe.cp.context.service;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Instant;

final class ContextProjectionEpochSupport {

    private static final Logger logger = LoggerFactory.getLogger(ContextProjectionEpochSupport.class);
    private final ObjectMapper objectMapper;

    ContextProjectionEpochSupport(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    void emptyContextSlots(ObjectNode context) {
        ObjectNode epoch = objectMapper.createObjectNode();
        epoch.put("epoch_id", "");
        epoch.put("source_hash", "");
        epoch.put("summary_hash", "");
        epoch.put("l1_root_id", "");
        epoch.set("system_messages", objectMapper.createArrayNode());
        epoch.set("l1_sources", objectMapper.createArrayNode());
        epoch.put("l1_rendered", "");
        epoch.set("sources", objectMapper.createArrayNode());
        epoch.set("env_roots", objectMapper.createObjectNode());
        context.set("epoch", epoch);
    }

    void setEpoch(ObjectNode context, ObjectNode payload) {
        ObjectNode epoch = objectMapper.createObjectNode();
        if (payload.has("epoch_id")) {
            epoch.put("epoch_id", payload.path("epoch_id").asText());
        }
        if (payload.has("source_hash")) {
            epoch.put("source_hash", payload.path("source_hash").asText());
        }
        if (payload.has("summary_hash")) {
            epoch.put("summary_hash", payload.path("summary_hash").asText());
        }
        ArrayNode systemMessages = objectMapper.createArrayNode();
        if (payload.has("system_messages") && payload.get("system_messages").isArray()) {
            payload.get("system_messages").forEach(node -> systemMessages.add(node.asText()));
        }
        epoch.set("system_messages", systemMessages);
        ArrayNode l1Sources = objectMapper.createArrayNode();
        if (payload.has("l1_sources") && payload.get("l1_sources").isArray()) {
            payload.get("l1_sources").forEach(l1Sources::add);
        }
        epoch.set("l1_sources", l1Sources);
        epoch.put("l1_rendered", payload.path("l1_rendered").asText(""));
        // Restore state/fact keys when an epoch payload carries them; an absent
        // key stays unwritten and the reader applies its default inference.
        for (String field : java.util.List.of(
                "l1_status", "l1_root_id", "env_status", "env_cwd", "env_platform", "env_shell",
                "env_observed_at")) {
            if (payload.has(field)) {
                epoch.set(field, payload.get(field));
            }
        }
        if (payload.has("env_roots") && payload.get("env_roots").isObject()) {
            epoch.set("env_roots", payload.get("env_roots").deepCopy());
        }
        ArrayNode sources = objectMapper.createArrayNode();
        if (payload.has("snapshot") && payload.get("snapshot").has("sources")) {
            payload.get("snapshot").get("sources").forEach(sources::add);
        }
        epoch.set("sources", sources);
        context.set("epoch", epoch);
    }

    /** Replace the L1 slot only; preserve SUM ({@code system_messages} / {@code summary_hash}). */
    void applySourceChanged(ObjectNode context, ObjectNode payload) {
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
        String status = payload.path("status").asText("updated");
        String hash = payload.path("source_hash").asText("");
        // Canonical l1_status: prefer the explicit key, else derive from the
        // emission vocabulary so replaying an older event yields the frozen enum
        // without rewriting stored rows.
        String l1Status = resolveL1Status(payload, status);
        boolean clearSlot = L1_CLEAR_STATUSES.contains(l1Status);
        if (clearSlot) {
            epoch.put("source_hash", "");
            epoch.put("l1_rendered", "");
            ((ArrayNode) epoch.get("l1_sources")).removeAll();
            // A cleared slot must also drop the {@code sources} array —
            // otherwise replay can fall back to it unmarked.
            ((ArrayNode) epoch.get("sources")).removeAll();
        } else {
            epoch.put("source_hash", hash);
            epoch.put("l1_rendered", payload.path("rendered_text").asText(""));
            ArrayNode l1 = (ArrayNode) epoch.get("l1_sources");
            if (l1 == null) {
                l1 = objectMapper.createArrayNode();
                epoch.set("l1_sources", l1);
            }
            l1.removeAll();
            if (payload.has("l1_sources") && payload.get("l1_sources").isArray()) {
                payload.get("l1_sources").forEach(l1::add);
            } else if (payload.has("sources") && payload.get("sources").isArray()) {
                payload.get("sources").forEach(l1::add);
            }
        }
        if (payload.hasNonNull("root_id")) {
            epoch.put("l1_root_id", payload.path("root_id").asText());
        }
        if (l1Status != null) {
            epoch.put("l1_status", l1Status);
        }
        // Mirror the source facts under metadata.context_sources without
        // inventing a new projection root key.
        ObjectNode meta = (ObjectNode) context.get("metadata");
        ObjectNode sourcesMeta = objectMapper.createObjectNode();
        sourcesMeta.put("status", status);
        sourcesMeta.put("source_hash", hash);
        if (epoch.hasNonNull("l1_root_id")) {
            sourcesMeta.put("root_id", epoch.path("l1_root_id").asText());
        }
        sourcesMeta.put("updated_at", Instant.now().toString());
        meta.set("context_sources", sourcesMeta);
    }

    /**
     * New key wins; an event without one maps created/updated to ok and keeps
     * failed/missing/unavailable as reported.
     */
    static String resolveL1Status(ObjectNode payload, String legacyStatus) {
        if (payload.hasNonNull("l1_status")) {
            String value = payload.get("l1_status").asText();
            if (!value.isBlank()) {
                return value;
            }
        }
        return switch (legacyStatus) {
            case "created", "updated" -> "ok";
            case "failed", "missing", "unavailable", "unknown" -> legacyStatus;
            default -> null; // unchanged/absent: leave the key unwritten so the reader infers.
        };
    }

    /** Statuses that clear the L1 slot: the fail-closed family. */
    static final java.util.Set<String> L1_CLEAR_STATUSES =
            java.util.Set.of("failed", "missing", "unavailable");

    void applyEnvUpdated(ObjectNode context, ObjectNode payload) {
        ObjectNode epoch = (ObjectNode) context.get("epoch");
        if (epoch == null) {
            emptyContextSlots(context);
            epoch = (ObjectNode) context.get("epoch");
        }
        if (payload.has("env_roots") && payload.get("env_roots").isObject()) {
            epoch.set("env_roots", payload.get("env_roots").deepCopy());
        }
        String rootId = payload.path("root_id").asText("");
        String workingRootId = payload.path("working_root_id").asText("");
        boolean workingProjection = rootId.isBlank()
                || workingRootId.isBlank()
                || rootId.equals(workingRootId);
        if (workingProjection) {
            epoch.put("env_branch", payload.path("branch").asText(""));
            epoch.put("env_head", payload.path("head").asText(""));
            epoch.put("env_is_repository", payload.path("is_repository").asBoolean(false));
            // Status, observation time and Runtime-reported env facts. An older
            // event lacks these keys, so they stay unwritten and the reader treats
            // a missing env_status as unknown.
            copyEnvFact(payload, epoch, "env_status");
            copyEnvFact(payload, epoch, "env_cwd");
            copyEnvFact(payload, epoch, "env_platform");
            copyEnvFact(payload, epoch, "env_shell");
            copyEnvFact(payload, epoch, "env_observed_at");
        }
    }

    static void copyEnvFact(ObjectNode payload, ObjectNode epoch, String field) {
        if (payload.has(field)) {
            epoch.set(field, payload.get(field));
        }
    }

    void setWorkspaceAndUser(ObjectNode context, ObjectNode payload) {
        if (payload.has("workspace_id")) {
            context.put("workspace_id", payload.path("workspace_id").asText());
        }
        if (payload.has("user_id")) {
            context.put("user_id", payload.path("user_id").asText());
        }
    }

    void clearRuntimeState(ObjectNode context) {
        context.set("runtime_state", objectMapper.createObjectNode());
    }

}
