package com.cc01cc.p.xihe.cp.event;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * task-1912: the closed payload of the three assembled guard facts.
 *
 * <p>The advisors read exactly these fields, so the producer and the advisor cannot drift: the
 * constants below are the one spelling, and {@link TriggerEventValidation} refuses an event whose
 * payload is missing any of them. Every fact here is CP-observable at the moment the run's context /
 * tool / skill surface is assembled; nothing is copied from the model, the Agent process or the
 * client.</p>
 *
 * <p><b>What a ref may be.</b> Refs are bounded identifiers ("<type>:<id>"), never surface bodies:
 * {@code run:…}, {@code context-source:<path>}, {@code tool:<toolId>}, {@code skill:<skillId>},
 * {@code memory:<id>}. The advisors append at most four of them to the reason, so a ref list is
 * always safe to present.</p>
 */
public final class TriggerAssembledPayload {

    public static final String RUN_ID = "runId";
    public static final String SESSION_ID = "sessionId";
    public static final String BUDGET_USED = "budgetUsed";
    public static final String BUDGET_LIMIT = "budgetLimit";
    public static final String COMPRESSED = "compressed";
    public static final String SOURCES = "sources";
    public static final String REFS = "refs";
    public static final String TOOL_MODE = "toolMode";
    public static final String TASK_SUMMARY = "taskSummary";
    public static final String AVAILABLE_TOOLS = "availableTools";
    public static final String ALLOWED_TOOLS = "allowedTools";
    public static final String CALL_HISTORY = "callHistory";
    public static final String BOUND_SKILLS = "boundSkills";
    public static final String HIT_RECORDS = "hitRecords";

    private static final int MAX_LIST = 200;
    private static final int MAX_REF = 300;
    private static final int MAX_SUMMARY = 800;

    private TriggerAssembledPayload() {
    }

    /** One assembled-surface observation, already resolved by the CP conversation pipeline. */
    public record Fact(
            TriggerTypes.EventType type,
            UUID workspaceId,
            String runId,
            String sessionId,
            UUID agentPrincipalId,
            UUID actorUserId,
            int budgetUsed,
            int budgetLimit,
            boolean compressed,
            List<String> sources,
            String toolMode,
            String taskSummary,
            List<String> availableTools,
            List<String> allowedTools,
            List<String> callHistory,
            List<String> boundSkills,
            List<String> hitRecords,
            List<String> refs,
            Instant occurredAt) {

        public Fact {
            sources = bounded(sources, MAX_LIST, MAX_REF);
            availableTools = bounded(availableTools, MAX_LIST, MAX_REF);
            allowedTools = bounded(allowedTools, MAX_LIST, MAX_REF);
            callHistory = bounded(callHistory, MAX_LIST, MAX_REF);
            boundSkills = bounded(boundSkills, MAX_LIST, MAX_REF);
            hitRecords = bounded(hitRecords, MAX_LIST, MAX_REF);
            refs = bounded(refs, MAX_LIST, MAX_REF);
            taskSummary = taskSummary == null ? ""
                    : truncate(taskSummary.strip(), MAX_SUMMARY);
            budgetUsed = Math.max(0, budgetUsed);
            budgetLimit = Math.max(0, budgetLimit);
            occurredAt = occurredAt == null ? Instant.now() : occurredAt;
        }
    }

    /**
     * Builds the immutable event draft for the fact. The caller publishes it inside the transaction
     * that owns the assembly (or, for the terminal usage fact, a standalone administrative publish).
     */
    public static TriggerRecords.EventDraft eventDraft(ObjectMapper mapper, Fact fact) {
        if (fact == null || fact.type() == null) {
            throw new IllegalArgumentException("assembled fact is required");
        }
        if (fact.workspaceId() == null) {
            throw new IllegalArgumentException("assembled facts are workspace-scoped");
        }
        if (fact.runId() == null || fact.runId().isBlank()
                || fact.sessionId() == null || fact.sessionId().isBlank()) {
            throw new IllegalArgumentException("assembled facts require runId and sessionId");
        }
        ObjectNode payload = payload(mapper, fact);
        String eventKey = fact.type().wireName() + ":" + fact.runId();
        TriggerTypes.ActorKind actorKind = fact.agentPrincipalId() == null
                ? TriggerTypes.ActorKind.USER : TriggerTypes.ActorKind.AGENT;
        String actorId = fact.agentPrincipalId() == null
                ? (fact.actorUserId() == null ? "unknown" : fact.actorUserId().toString())
                : fact.agentPrincipalId().toString();
        return new TriggerRecords.EventDraft(
                eventKey,
                fact.type(),
                fact.workspaceId(),
                fact.type().sourceKind(),
                fact.runId(),
                actorKind,
                actorId,
                "run",
                fact.runId(),
                null,
                fact.type().visibility(),
                fact.occurredAt(),
                payload,
                fact.runId(),
                null,
                null,
                0);
    }

    static ObjectNode payload(ObjectMapper mapper, Fact fact) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put(RUN_ID, fact.runId());
        payload.put(SESSION_ID, fact.sessionId());
        switch (fact.type()) {
            case RUN_CONTEXT_ASSEMBLED -> {
                payload.put(BUDGET_USED, fact.budgetUsed());
                payload.put(BUDGET_LIMIT, fact.budgetLimit());
                payload.put(COMPRESSED, fact.compressed());
                putArray(payload, SOURCES, fact.sources());
            }
            case TOOL_SURFACE_ASSEMBLED -> {
                payload.put(TOOL_MODE, fact.toolMode() == null ? "none" : fact.toolMode());
                payload.put(TASK_SUMMARY, fact.taskSummary());
                putArray(payload, AVAILABLE_TOOLS, fact.availableTools());
                putArray(payload, ALLOWED_TOOLS, fact.allowedTools());
                putArray(payload, CALL_HISTORY, fact.callHistory());
            }
            case SKILL_SURFACE_ASSEMBLED -> {
                payload.put(TASK_SUMMARY, fact.taskSummary());
                putArray(payload, BOUND_SKILLS, fact.boundSkills());
                putArray(payload, HIT_RECORDS, fact.hitRecords());
            }
            default -> throw new IllegalArgumentException(
                    "not an assembled guard event: " + fact.type().wireName());
        }
        putArray(payload, REFS, fact.refs());
        return payload;
    }

    private static void putArray(ObjectNode payload, String field, List<String> values) {
        ArrayNode array = payload.putArray(field);
        if (values != null) {
            values.forEach(array::add);
        }
    }

    private static List<String> bounded(List<String> values, int maxItems, int maxLength) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        List<String> result = new java.util.ArrayList<>(Math.min(values.size(), maxItems));
        for (String value : values) {
            if (result.size() >= maxItems) {
                break;
            }
            if (value == null || value.isBlank()) {
                continue;
            }
            result.add(truncate(value.strip(), maxLength));
        }
        return List.copyOf(result);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
