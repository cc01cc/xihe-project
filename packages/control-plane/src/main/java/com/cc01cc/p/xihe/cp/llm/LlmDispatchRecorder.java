package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.ChatRunProviderRequest;
import com.cc01cc.p.xihe.cp.llm.LlmDispatchResolver.LeaseIdentity;
import com.cc01cc.p.xihe.cp.repository.ChatRunProviderRequestRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Persists one record per actual outbound attempt (task-1201 + task-1233).
 *
 * <ol>
 *   <li><b>audit</b> — one {@code chat_run_provider_requests} row at {@code tier=metadata} per attempt
 *       (retries included), carrying sha256 + status + timings + outcome. The table has no header
 *       column, so the provider key can never land in it.</li>
 *   <li><b>usage</b> — a {@code llm.usage} event only when the provider reported usage, tagged with
 *       the attempt number so retry-incurred billing stays visible.</li>
 * </ol>
 */
@Service
public class LlmDispatchRecorder {

    private static final Logger logger = LoggerFactory.getLogger(LlmDispatchRecorder.class);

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
    public void recordAttempt(ChatRun run,
                              String apiTypeId,
                              int apiTypeVersion,
                              String model,
                              byte[] payload,
                              int httpStatus,
                              boolean streamed,
                              long ttftMs,
                              long totalMs,
                              LlmUsage usage,
                              String authSchemeToken,
                              int attempt,
                              String outcome) {
        int providerStep = providerRequests.findByRunIdOrderByProviderStepAsc(run.getId()).size() + 1;
        String sha256 = sha256(payload);

        ObjectNode audit = mapper.createObjectNode();
        audit.put("source", "cp-passthrough");
        audit.put("authScheme", authSchemeToken);
        audit.put("attempt", attempt);
        audit.put("outcome", outcome);
        ObjectNode usageNode = audit.putObject("usage");
        putNullable(usageNode, "inputTokens", usage.inputTokens());
        putNullable(usageNode, "outputTokens", usage.outputTokens());
        putNullable(usageNode, "cacheReadInputTokens", usage.cacheReadInputTokens());
        putNullable(usageNode, "cacheWriteInputTokens", usage.cacheWriteInputTokens());

        providerRequests.insertStep(
                run.getId(),
                providerStep,
                attempt,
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
                httpStatus,
                streamed,
                null,
                (int) Math.min(Integer.MAX_VALUE, ttftMs),
                (int) Math.min(Integer.MAX_VALUE, totalMs),
                sha256,
                (long) payload.length,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                usage.cacheReadInputTokens(),
                usage.cacheWriteInputTokens(),
                null,
                null,
                audit.toString());

        if (!usage.isEmpty()) {
            Map<String, Object> usagePayload = new LinkedHashMap<>();
            putIfPresent(usagePayload, "inputTokens", usage.inputTokens());
            putIfPresent(usagePayload, "outputTokens", usage.outputTokens());
            putIfPresent(usagePayload, "cacheReadInputTokens", usage.cacheReadInputTokens());
            putIfPresent(usagePayload, "cacheWriteInputTokens", usage.cacheWriteInputTokens());
            putIfPresent(usagePayload, "totalTokens", usage.totalTokens());
            usagePayload.put("source", "cp-passthrough");
            usagePayload.put("attempt", attempt);
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("usage", usagePayload);
            eventStore.append(run.getSessionId(), run.getWorkspaceId(), run.getUserId(),
                    "llm.usage", envelope, run.getId().toString());
        }
    }

    /**
     * Record one attempt made under a connection-scoped credential lease (judge / template probe,
     * task-1284). Such a call has no chat run, so it cannot write the run-keyed
     * {@code chat_run_provider_requests} row. CP still self-scans usage (D-1954):
     *
     * <ul>
     *   <li><b>judge</b> carries a session — the same {@code llm.usage} event the run path emits, so
     *       the scan lands in the session ledger;</li>
     *   <li><b>probe</b> carries no session — there is no session row to attach to, so the scanned
     *       usage is surfaced on the audit log (readable, never silently dropped).</li>
     * </ul>
     */
    public void recordLeaseAttempt(LeaseIdentity identity,
                                   String apiTypeId,
                                   int apiTypeVersion,
                                   String model,
                                   byte[] payload,
                                   int httpStatus,
                                   boolean streamed,
                                   long ttftMs,
                                   long totalMs,
                                   LlmUsage usage,
                                   String authSchemeToken,
                                   int attempt,
                                   String outcome) {
        String sha256 = sha256(payload);
        boolean hasSession = identity != null
                && identity.sessionId() != null && !identity.sessionId().isBlank();
        if (!hasSession) {
            logger.info("[LLM] service=cp event=lease_dispatch_nosession apiType={}@{} model={} "
                            + "status={} streamed={} ttftMs={} totalMs={} sha256={} outcome={} attempt={} "
                            + "authScheme={} usageIn={} usageOut={}",
                    apiTypeId, apiTypeVersion, model, httpStatus, streamed, ttftMs, totalMs, sha256,
                    outcome, attempt, authSchemeToken, usage.inputTokens(), usage.outputTokens());
            return;
        }
        logger.info("[LLM] service=cp event=lease_dispatch sessionId={} apiType={}@{} model={} "
                        + "status={} streamed={} ttftMs={} totalMs={} sha256={} outcome={} attempt={} "
                        + "authScheme={} usageIn={} usageOut={}",
                identity.sessionId(), apiTypeId, apiTypeVersion, model, httpStatus, streamed, ttftMs,
                totalMs, sha256, outcome, attempt, authSchemeToken,
                usage.inputTokens(), usage.outputTokens());
        if (usage.isEmpty()) {
            return;
        }
        Map<String, Object> usagePayload = new LinkedHashMap<>();
        putIfPresent(usagePayload, "inputTokens", usage.inputTokens());
        putIfPresent(usagePayload, "outputTokens", usage.outputTokens());
        putIfPresent(usagePayload, "cacheReadInputTokens", usage.cacheReadInputTokens());
        putIfPresent(usagePayload, "cacheWriteInputTokens", usage.cacheWriteInputTokens());
        putIfPresent(usagePayload, "totalTokens", usage.totalTokens());
        usagePayload.put("source", "cp-passthrough-lease");
        usagePayload.put("attempt", attempt);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("usage", usagePayload);
        eventStore.append(identity.sessionId(), identity.workspaceId(), identity.userId(),
                "llm.usage", envelope, null);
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
