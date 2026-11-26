package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.ChatRunProviderRequest;
import com.cc01cc.p.xihe.cp.repository.ChatRunProviderRequestRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Persists the two records a CP-side dispatch owes (task-1201):
 * <ol>
 *   <li><b>audit</b> — one {@code chat_run_provider_requests} row at {@code tier=metadata}: sha256 +
 *       byte count + status + timings + normalized usage. The tier keeps bodies NULL by design, and
 *       the table has no header column at all, so the provider key can never land in it.</li>
 *   <li><b>usage</b> — a {@code llm.usage} ContextEvent from CP's own scan, so metering no longer
 *       depends on the Agent's self-report.</li>
 * </ol>
 */
@Service
public class LlmDispatchRecorder {

    private final ChatRunProviderRequestRepository providerRequests;
    private final EventStoreService eventStore;
    private final ObjectMapper mapper;

    public LlmDispatchRecorder(ChatRunProviderRequestRepository providerRequests,
                               EventStoreService eventStore,
                               ObjectMapper mapper) {
        this.providerRequests = providerRequests;
        this.eventStore = eventStore;
        this.mapper = mapper;
    }

    @Transactional
    public void record(ChatRun run,
                       String apiTypeId,
                       int apiTypeVersion,
                       String model,
                       byte[] payload,
                       LlmDispatchResult result,
                       String authSchemeToken) {
        int providerStep = providerRequests.findByRunIdOrderByProviderStepAsc(run.getId()).size() + 1;
        String sha256 = sha256(payload);

        ObjectNode audit = mapper.createObjectNode();
        audit.put("source", "cp-passthrough");
        audit.put("authScheme", authSchemeToken);
        ObjectNode usageNode = audit.putObject("usage");
        putNullable(usageNode, "inputTokens", result.usage().inputTokens());
        putNullable(usageNode, "outputTokens", result.usage().outputTokens());
        putNullable(usageNode, "cacheReadInputTokens", result.usage().cacheReadInputTokens());
        putNullable(usageNode, "cacheWriteInputTokens", result.usage().cacheWriteInputTokens());

        providerRequests.insertStep(
                run.getId(),
                providerStep,
                1,
                apiTypeId,
                apiTypeVersion,
                model == null ? "" : model,
                0,
                0,
                payload.length,
                "{}",
                "{}",
                "{}",
                Instant.now(),
                ChatRunProviderRequest.TIER_METADATA,
                result.httpStatus(),
                result.streamed(),
                null,
                (int) Math.min(Integer.MAX_VALUE, result.ttftMs()),
                (int) Math.min(Integer.MAX_VALUE, result.totalMs()),
                sha256,
                (long) payload.length,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                result.usage().cacheReadInputTokens(),
                result.usage().cacheWriteInputTokens(),
                null,
                null,
                audit.toString());

        if (!result.usage().isEmpty()) {
            Map<String, Object> usage = new LinkedHashMap<>();
            putIfPresent(usage, "inputTokens", result.usage().inputTokens());
            putIfPresent(usage, "outputTokens", result.usage().outputTokens());
            putIfPresent(usage, "cacheReadInputTokens", result.usage().cacheReadInputTokens());
            putIfPresent(usage, "cacheWriteInputTokens", result.usage().cacheWriteInputTokens());
            putIfPresent(usage, "totalTokens", result.usage().totalTokens());
            usage.put("source", "cp-passthrough");
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("usage", usage);
            eventStore.append(run.getSessionId(), run.getWorkspaceId(), run.getUserId(),
                    "llm.usage", envelope, run.getId().toString());
        }
    }

    private static void putNullable(ObjectNode node, String field, Long value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static void putIfPresent(Map<String, Object> target, String field, Long value) {
        if (value != null) {
            target.put(field, value);
        }
    }

    static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
