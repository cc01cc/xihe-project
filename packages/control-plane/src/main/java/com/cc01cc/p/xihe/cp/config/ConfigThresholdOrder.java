package com.cc01cc.p.xihe.cp.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * task-1537 item 3: {@code softThresholdPct} must stay below {@code hardThresholdPct}.
 *
 * <p>The seven-column declaration table expresses per-key constraints only; a relation between two
 * keys cannot be written as {@code min}/{@code max}, so the rule is code — but it runs on the write
 * path (not just in docs). Checked in the shared {@code defaults} block and in every per-model
 * override ({@code models.<model>}), because that is where the pair is consumed.</p>
 */
final class ConfigThresholdOrder {

    private ConfigThresholdOrder() {
    }

    static void validate(ObjectMapper objectMapper, Map<String, String> entries) {
        String defaultsRaw = entries.get("defaults");
        if (defaultsRaw != null && !defaultsRaw.isBlank()) {
            JsonNode defaults = read(objectMapper, defaultsRaw, "model-config.defaults");
            if (defaults.isObject()) {
                requireSoftBelowHard("model-config.defaults", defaults);
            }
        }
        String modelsRaw = entries.get("models");
        if (modelsRaw == null || modelsRaw.isBlank()) {
            return;
        }
        JsonNode models = read(objectMapper, modelsRaw, "model-config.models");
        if (models.isObject()) {
            models.fields().forEachRemaining(entry ->
                    requireSoftBelowHard("model-config.models." + entry.getKey(), entry.getValue()));
        }
    }

    private static JsonNode read(ObjectMapper objectMapper, String raw, String owner) {
        try {
            return objectMapper.readTree(raw);
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException(owner + " must be valid JSON", invalid);
        }
    }

    private static void requireSoftBelowHard(String owner, JsonNode node) {
        if (!node.isObject()) {
            return;
        }
        JsonNode soft = node.get("softThresholdPct");
        JsonNode hard = node.get("hardThresholdPct");
        if (soft == null || hard == null || !soft.isNumber() || !hard.isNumber()) {
            return; // compare only when both sides are present and numeric
        }
        if (soft.decimalValue().compareTo(hard.decimalValue()) >= 0) {
            throw new IllegalArgumentException(
                    owner + ": softThresholdPct (" + soft.decimalValue().toPlainString()
                            + ") must be below hardThresholdPct (" + hard.decimalValue().toPlainString() + ")");
        }
    }
}
