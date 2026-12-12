package com.cc01cc.p.xihe.cp.chat;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.cc01cc.p.xihe.cp.context.service.ContextProjectionService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
public class ContextFingerprintRecorder {
    private static final Logger log = LoggerFactory.getLogger(ContextFingerprintRecorder.class);
    private static final String CONTEXT_POLICY_DOMAIN = "model-config";
    private static final String FINGERPRINT_FLAG = "fingerprintEnabled";
    private final ChatRunRepository chatRunRepository;
    private final ContextProjectionService projectionService;
    private final ObjectMapper objectMapper;
    public ContextFingerprintRecorder(ChatRunRepository chatRunRepository,
                                      ContextProjectionService projectionService,
                                      ObjectMapper objectMapper) {
        this.chatRunRepository = chatRunRepository;
        this.projectionService = projectionService;
        this.objectMapper = objectMapper;
    }
    public record RecordInput(String runId,
                              String sessionId,
                              String branchId,
                              String userId,
                              String workspaceId,
                              JsonNode templateSnapshot,
                              JsonNode skillsSnapshot,
                              String content,
                              Map<String, Object> componentSources,
                              String instructions,
                              Map<String, Object> runConfig,
                              Map<String, Object> outbound) {}
    public void recordFirstDispatch(RecordInput input) {
        if (input == null || input.runId() == null || input.runId().isBlank()) {
            log.warn("[CONTEXT-FINGERPRINT] event=record_skipped reason=no_run_id");
            return;
        }
        try {
            ObjectNode document = workspaceEnabled(input)
                    ? buildDocument(input)
                    : ContextFingerprintCalculator.disabled();
            write(input.runId(), document);
        } catch (RuntimeException exception) {
            log.warn("[CONTEXT-FINGERPRINT] event=collect_failed runId={} reason={}",
                    input.runId(), exception.getClass().getSimpleName(), exception);
            write(input.runId(), ContextFingerprintCalculator.error("HASH_FAILED"));
        }
    }
    ObjectNode buildDocument(RecordInput input) {
        Map<String, Object> layers = new LinkedHashMap<>();
        layers.put("template", FingerprintPayloadNormalizer.normalize(input.templateSnapshot()));
        layers.put("skills", FingerprintPayloadNormalizer.normalize(input.skillsSnapshot()));
        layers.put("history", FingerprintPayloadNormalizer.normalize(
                historyLayer(input.sessionId(), input.branchId())));
        layers.put("memory", FingerprintPayloadNormalizer.memorySources(
                input.componentSources(), input.templateSnapshot()));
        layers.put("userInput", Map.of("content", input.content() == null ? "" : input.content()));
        layers.put("attachments", FingerprintPayloadNormalizer.normalize(attachments(input.outbound())));
        layers.put("config", FingerprintPayloadNormalizer.normalize(configLayer(input)));
        layers.put("tools", new ContextFingerprintCalculator.Unavailable("agent_side"));
        return ContextFingerprintCalculator.calculate(layers, outboundForHash(input.outbound()), 1);
    }
    private Object historyLayer(String sessionId, String branchId) {
        try {
            return projectionService.currentHistoryMessages(sessionId, branchId);
        } catch (RuntimeException exception) {
            log.warn("[CONTEXT-FINGERPRINT] event=history_unreadable reason={}",
                    exception.getClass().getSimpleName());
            return new ContextFingerprintCalculator.Unavailable("history_unreadable");
        }
    }
    private static Map<String, Object> attachments(Map<String, Object> outbound) {
        Map<String, Object> attachments = new LinkedHashMap<>();
        for (String key : List.of("images", "attachments", "pathMentions")) {
            if (outbound != null && outbound.containsKey(key)) {
                attachments.put(key, outbound.get(key));
            }
        }
        return attachments;
    }
    private static Map<String, Object> configLayer(RecordInput input) {
        Map<String, Object> config = new LinkedHashMap<>();
        if (input.instructions() != null) {
            config.put("instructions", input.instructions());
        }
        if (input.runConfig() != null && !input.runConfig().isEmpty()) {
            config.put("runConfig", input.runConfig());
        }
        return config;
    }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> outboundForHash(Map<String, Object> outbound) {
        if (outbound == null) {
            return null;
        }
        return (Map<String, Object>) FingerprintPayloadNormalizer.normalize(outbound);
    }
    private boolean workspaceEnabled(RecordInput input) {
        try {
            Map<String, Object> runConfig = input.runConfig();
            if (runConfig == null) {
                return true;
            }
            JsonNode defaults = objectMapper.valueToTree(runConfig)
                    .path("values").path(CONTEXT_POLICY_DOMAIN).path("defaults");
            if (defaults.isMissingNode() || defaults.isNull()) {
                return true;
            }
            JsonNode flag = defaults.isTextual()
                    ? objectMapper.readTree(defaults.asText()).path(FINGERPRINT_FLAG)
                    : defaults.path(FINGERPRINT_FLAG);
            return !flag.isBoolean() || flag.asBoolean();
        } catch (RuntimeException exception) {
            log.warn("[CONTEXT-FINGERPRINT] event=run_config_read_failed default=enabled reason={}",
                    exception.getClass().getSimpleName());
            return true;
        }
    }
    private void write(String runId, ObjectNode document) {
        try {
            UUID runUuid = UUID.fromString(runId);
            int updated = chatRunRepository.recordContextFingerprint(runUuid, document.toString());
            if (updated == 0) {
                log.debug("[CONTEXT-FINGERPRINT] event=write_skipped runId={} reason=already_recorded", runId);
            }
        } catch (RuntimeException exception) {
            log.warn("[CONTEXT-FINGERPRINT] event=write_failed runId={} reason={}",
                    runId, exception.getClass().getSimpleName());
        }
    }
}
