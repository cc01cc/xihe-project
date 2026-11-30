package com.cc01cc.p.xihe.cp.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Service
public class ApiInputTypeService {

    private static final Logger logger = LoggerFactory.getLogger(ApiInputTypeService.class);
    private static final List<String> OPERATIONS = List.of("chat", "embedding");

    private final List<Map<String, Object>> definitions;

    public ApiInputTypeService(ObjectMapper objectMapper) {
        try (var input = new ClassPathResource("api-input-types/api-input-types.json").getInputStream()) {
            JsonNode root = objectMapper.readTree(input);
            if (!root.isArray()) {
                throw new IllegalStateException("API Type registry must be a JSON array");
            }
            List<Map<String, Object>> loaded = objectMapper.convertValue(
                    root, new TypeReference<List<Map<String, Object>>>() {});
            validate(loaded);
            definitions = loaded.stream().map(ApiInputTypeService::immutableDefinition).toList();
        } catch (IOException | RuntimeException e) {
            logger.error("API Type registry initialization failed", e);
            throw new IllegalStateException("API Type registry initialization failed", e);
        }
    }

    private void validate(List<Map<String, Object>> loaded) {
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (Map<String, Object> definition : loaded) {
            String id = Objects.toString(definition.get("apiTypeId"), "");
            int version = definition.get("version") instanceof Integer integer ? integer : -1;
            String operation = Objects.toString(definition.get("operation"), "");
            if (id.isBlank() || version < 1 || !OPERATIONS.contains(operation)) {
                throw new IllegalStateException("Invalid API Type definition");
            }
            for (String field : List.of("shape", "authScheme", "method", "path", "requestShape",
                    "responseShape", "streamShape", "requiredBaseSuffix")) {
                if (!(definition.get(field) instanceof String value) || value.isBlank()) {
                    throw new IllegalStateException("API Type missing contract field: " + field);
                }
            }
            if (!"POST".equals(definition.get("method"))
                    || !Objects.toString(definition.get("path"), "").startsWith("/")
                    || !Objects.toString(definition.get("requiredBaseSuffix"), "").startsWith("/")) {
                throw new IllegalStateException("Invalid API Type method/path/base suffix");
            }
            if ("chat".equals(operation)) {
                validateChatWire(definition.get("wire"));
            }
            if (!keys.add(id + "@" + version)) {
                throw new IllegalStateException("Duplicate API Type id/version: " + id + "@" + version);
            }
        }
    }

    private void validateChatWire(Object rawWire) {
        if (!(rawWire instanceof Map<?, ?> wire)) {
            throw new IllegalStateException("Chat API Type is missing wire profile");
        }
        for (String field : List.of("renderer", "parser", "history")) {
            if (!(wire.get(field) instanceof String value) || value.isBlank()) {
                throw new IllegalStateException("API Type wire profile missing field: " + field);
            }
        }
        if (wire.containsKey("visionRenderer")
                && (!(wire.get("visionRenderer") instanceof String value) || value.isBlank())) {
            throw new IllegalStateException("API Type wire visionRenderer must be a non-blank string");
        }
        if (!(wire.get("streamEvents") instanceof Map<?, ?> events)) {
            throw new IllegalStateException("API Type wire profile is missing streamEvents");
        }
        for (String field : List.of("done", "start", "blockStart", "blockDelta", "blockStop",
                "messageDelta", "textDelta", "reasoningDelta", "complete", "error", "ping")) {
            if (!(events.get(field) instanceof List<?> names)
                    || names.stream().anyMatch(name -> !(name instanceof String value) || value.isBlank())) {
                throw new IllegalStateException("API Type streamEvents." + field + " must be a string array");
            }
        }
        if (events.containsKey("eventPrefix")
                && (!(events.get("eventPrefix") instanceof String value) || value.isBlank())) {
            throw new IllegalStateException("API Type streamEvents.eventPrefix must be a non-blank string");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> immutableDefinition(Map<String, Object> definition) {
        return (Map<String, Object>) immutableValue(definition);
    }

    private static Object immutableValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalStateException("API Type contract keys must be strings");
                }
                copy.put(key, immutableValue(entry.getValue()));
            }
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            return Collections.unmodifiableList(list.stream().map(ApiInputTypeService::immutableValue).toList());
        }
        if (value instanceof String || value instanceof Integer || value instanceof Boolean) {
            return value;
        }
        throw new IllegalStateException("API Type contract fields must be immutable JSON scalars, arrays or objects");
    }

    public List<Map<String, Object>> list() {
        return definitions;
    }

    public Optional<Map<String, Object>> find(String apiTypeId, int version) {
        return definitions.stream()
                .filter(definition -> apiTypeId.equals(definition.get("apiTypeId"))
                        && definition.get("version") instanceof Number number
                        && number.intValue() == version)
                .findFirst();
    }

    public Map<String, Object> require(String apiTypeId, int version) {
        return find(apiTypeId, version)
                .orElseThrow(() -> new IllegalArgumentException("Unsupported API Type: " + apiTypeId + "@" + version));
    }

    public boolean contains(String apiTypeId, int version) {
        return find(apiTypeId, version).isPresent();
    }

    public String operation(String apiTypeId, int version) {
        return Objects.toString(require(apiTypeId, version).get("operation"), "");
    }

    /** Behaviour profile for this API Type; for chat this is the registry wire renderer/parser family. */
    public String shape(String apiTypeId, int version) {
        Map<String, Object> definition = require(apiTypeId, version);
        if (!"chat".equals(definition.get("operation"))) {
            return Objects.toString(definition.get("shape"), "");
        }
        Object wire = definition.get("wire");
        if (!(wire instanceof Map<?, ?> profile)) {
            throw new IllegalStateException("Chat API Type is missing wire profile: " + apiTypeId);
        }
        return Objects.toString(profile.get("renderer"), "");
    }

    /** Static base-URL path prefix required by this API Type (e.g. `/v1`). */
    public String requiredBaseSuffix(String apiTypeId, int version) {
        return Objects.toString(require(apiTypeId, version).get("requiredBaseSuffix"), "");
    }
}
