package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.policy.HookInvocation;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Pure multi-advisor merge for the generic advice channel.
 *
 * <p>The trigger advice channel selects the durable subscription and supplies the registered
 * advisors. This service only evaluates them and merges their presented verdicts; it never scans
 * principal hooks, writes advice asynchronously, approves, rejects or dispatches a tool.</p>
 *
 * <p>An approval-backed adapter supplies the event shape while these merge rules stay event-neutral:
 * the same presented allow/deny rows and the same idempotent deny priority are reused as the
 * advice catalog grows (task-1911).</p>
 */
@Service
public class AdviceMergeService {

    private static final Logger logger = LoggerFactory.getLogger(AdviceMergeService.class);
    static final int HOOKS_SECTION_VERSION = 1;

    private final ObjectMapper objectMapper;

    public AdviceMergeService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** One advisor outcome. Timeouts and advisor failures are normalized to {@code ask}. */
    public record Advice(String kind, HookVerdict verdict) {
    }

    /**
     * Evaluates exactly the advisors selected by the durable advice subscription.
     *
     * <p>This method is synchronous and side-effect free. The caller owns the two-second deadline
     * and the durable delivery settlement.</p>
     */
    public List<Advice> advise(ChatApproval approval, UUID participantId, UUID workspaceId,
                               List<HookAdvisor> advisors) {
        if (advisors == null || advisors.isEmpty()) {
            return List.of();
        }
        HookInvocation invocation = new HookInvocation(
                HookAdvisorRegistry.ACTION_APPROVAL_REQUESTED,
                invocationPayload(approval),
                UUID.fromString(approval.getSessionId()),
                UUID.fromString(approval.getRunId()),
                participantId,
                workspaceId);
        return advisors.stream().map(advisor -> adviseOne(approval, advisor, invocation)).toList();
    }

    /**
     * task-1912: evaluates the same advisors for an <b>assembled-surface</b> fact.
     *
     * <p>The approval form above is one event shape; the assembled guards are another. Both go
     * through this one evaluation seam and the same fail-closed normalisation (null/failure ⇒
     * {@code ask}), so a new advice catalog entry cannot accidentally get a second, more lenient
     * error policy. The merge target differs: an assembled fact has no approval row, so its
     * presentation is settled on the delivery and (when applied) recorded in the durable apply
     * table instead of {@code policy_summary}.</p>
     */
    public List<Advice> advise(String actionClass, JsonNode payload, UUID sessionId, UUID runId,
                               UUID participantId, UUID workspaceId, List<HookAdvisor> advisors) {
        if (advisors == null || advisors.isEmpty()) {
            return List.of();
        }
        HookInvocation invocation = new HookInvocation(actionClass, payload, sessionId, runId,
                participantId, workspaceId);
        return advisors.stream()
                .map(advisor -> adviseOne(invocation, advisor, runId))
                .toList();
    }

    private Advice adviseOne(ChatApproval approval, HookAdvisor advisor, HookInvocation invocation) {
        try {
            HookVerdict verdict = advisor.advise(invocation);
            if (verdict == null) {
                return new Advice(advisor.kind(), HookVerdict.ask("advisor returned no verdict"));
            }
            return new Advice(advisor.kind(), verdict);
        } catch (RuntimeException failure) {
            logger.warn("[LIFECYCLE] service=cp event=hook_advisor_failed requestId={} kind={} failureType={}",
                    approval.getRequestId(), advisor.kind(), failure.getClass().getSimpleName());
            return new Advice(advisor.kind(), HookVerdict.ask(
                    "advisor failed: " + failure.getClass().getSimpleName()));
        }
    }

    private Advice adviseOne(HookInvocation invocation, HookAdvisor advisor, UUID runId) {
        try {
            HookVerdict verdict = advisor.advise(invocation);
            if (verdict == null) {
                return new Advice(advisor.kind(), HookVerdict.ask("advisor returned no verdict"));
            }
            return new Advice(advisor.kind(), verdict);
        } catch (RuntimeException failure) {
            logger.warn("[LIFECYCLE] service=cp event=hook_advisor_failed runId={} kind={}"
                            + " failureType={}", runId, advisor.kind(),
                    failure.getClass().getSimpleName());
            return new Advice(advisor.kind(), HookVerdict.ask(
                    "advisor failed: " + failure.getClass().getSimpleName()));
        }
    }

    /**
     * Merges non-ask verdicts into the versioned hooks section with idempotent deny priority.
     *
     * <p>One kind has at most one presented entry. A stored deny is never replaced; a new deny
     * replaces a stored allow. Repeated delivery of the same allow cannot append a second row.</p>
     *
     * @return the updated JSON, or the original value when nothing changed
     */
    public String mergePolicySummary(String existingSummary, List<Advice> advice, Instant at) {
        if (advice == null || advice.stream().noneMatch(this::isPresented)) {
            return existingSummary;
        }
        try {
            ObjectNode root = existingSummary == null || existingSummary.isBlank()
                    ? objectMapper.createObjectNode()
                    : (ObjectNode) objectMapper.readTree(existingSummary);
            JsonNode existingHooks = root.get("hooks");
            ObjectNode hooks = existingHooks instanceof ObjectNode object
                    ? object : root.putObject("hooks");
            hooks.put("version", HOOKS_SECTION_VERSION);
            ArrayNode entries = hooks.withArray("advisors");
            boolean changed = false;
            for (Advice item : advice) {
                if (!isPresented(item)) {
                    continue;
                }
                String storedVerdict = HookVerdict.ALLOW.equals(item.verdict().decision())
                        ? "approve" : "deny";
                JsonNode existing = find(entries, item.kind());
                if (existing != null && "deny".equals(existing.path("verdict").asText())) {
                    continue;
                }
                if (existing != null && !"deny".equals(storedVerdict)) {
                    continue;
                }
                ObjectNode target = existing == null ? entries.addObject() : (ObjectNode) existing;
                target.put("kind", item.kind());
                target.put("verdict", storedVerdict);
                target.put("reason", item.verdict().reason());
                target.put("at", at.toString());
                changed = true;
            }
            return changed ? objectMapper.writeValueAsString(root) : existingSummary;
        } catch (Exception unparseable) {
            logger.warn("[LIFECYCLE] service=cp event=hook_advice_summary_patch_failed");
            return existingSummary;
        }
    }

    private boolean isPresented(Advice advice) {
        return advice != null && advice.verdict() != null
                && !HookVerdict.ASK.equals(advice.verdict().decision());
    }

    private static JsonNode find(ArrayNode entries, String kind) {
        for (JsonNode entry : entries) {
            if (kind.equals(entry.path("kind").asText())) {
                return entry;
            }
        }
        return null;
    }

    private ObjectNode invocationPayload(ChatApproval approval) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("requestId", approval.getRequestId().toString());
        payload.put("tool", approval.getTool() == null ? "" : approval.getTool());
        payload.put("action", approval.getAction() == null ? "" : approval.getAction());
        return payload;
    }
}
