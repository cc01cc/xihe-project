package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookInvocation;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * task-1912: context assembly advice. Never compresses or rewrites a run.
 *
 * <p>The fact is the run's context surface after assembly: budget use, compression flag and the
 * source list. Budget pressure produces {@code compress}; a compressed surface inside its window
 * produces {@code retain}; an unusable fact produces {@code ask}. No field is inferred.</p>
 */
@Service
public class ContextGuardAdvisor implements HookAdvisor {

    public static final String KIND = "context-guard";

    private static final Logger logger = LoggerFactory.getLogger(ContextGuardAdvisor.class);
    private static final double COMPRESS_RATIO = 0.80D;

    static final String CONTEXT_ASSEMBLED = "run.context.assembled";
    static final String TOOL_ASSEMBLED = "tool.surface.assembled";
    static final String SKILL_ASSEMBLED = "skill.surface.assembled";

    static final int MAX_LIST = 200;
    static final int MAX_REF = 300;
    static final int MAX_REASON = 800;

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public HookVerdict advise(HookInvocation invocation) {
        if (invocation == null
                || !CONTEXT_ASSEMBLED.equals(invocation.actionClass())) {
            return HookVerdict.ask("context guard requires run.context.assembled");
        }
        try {
            ContextFact fact = parseContext(invocation.payload());
            if (fact.budgetUsed() > fact.budgetLimit()) {
                return verdict("degrade",
                        "budget usage " + fact.budgetUsed() + "/" + fact.budgetLimit(),
                        fact.refs());
            }
            if (fact.usage() >= COMPRESS_RATIO) {
                return verdict("compress",
                        "budget usage " + fact.budgetUsed() + "/" + fact.budgetLimit(),
                        fact.refs());
            }
            if (fact.compressed()) {
                return verdict("retain",
                        "compressed surface remains within budget", fact.refs());
            }
            return verdict("retain", "budget has headroom", fact.refs());
        } catch (RuntimeException refused) {
            logger.warn("[LIFECYCLE] service=cp event=context_guard_input_refused reason={}",
                    refused.getMessage());
            return HookVerdict.ask("context guard input is invalid");
        }
    }

    /** Parsed context fact. Absence of any field is a refusal, never a default. */
    record ContextFact(String runId, String sessionId, int budgetUsed, int budgetLimit,
                       boolean compressed, List<String> sources, List<String> refs) {

        boolean plausible() {
            return budgetLimit > 0 && budgetUsed >= 0;
        }

        double usage() {
            return budgetLimit == 0 ? 0D : (double) budgetUsed / budgetLimit;
        }
    }

    static ContextFact parseContext(JsonNode payload) {
        String runId = text(payload, "runId", 100);
        String sessionId = text(payload, "sessionId", 100);
        int used = integer(payload, "budgetUsed");
        int limit = integer(payload, "budgetLimit");
        boolean compressed = bool(payload, "compressed");
        List<String> sources = strings(payload, "sources", MAX_LIST);
        List<String> refs = strings(payload, "refs", MAX_LIST);
        ContextFact fact = new ContextFact(runId, sessionId, used, limit, compressed, sources, refs);
        if (!fact.plausible()) {
            throw new IllegalArgumentException("context budget is missing or implausible");
        }
        return fact;
    }

    /**
     * A stable bounded answer. The reason includes the recommendation and at most four refs, so the
     * presentation carries provenance without copying surface bodies.
     */
    static HookVerdict verdict(String recommendation, String detail, List<String> refs) {
        StringBuilder reason = new StringBuilder(recommendation);
        if (detail != null && !detail.isBlank()) {
            reason.append(": ").append(detail.strip());
        }
        List<String> bounded = refs == null ? List.of() : refs.stream()
                .filter(ref -> ref != null && !ref.isBlank())
                .map(String::strip)
                .distinct()
                .limit(4)
                .toList();
        if (!bounded.isEmpty()) {
            reason.append(" refs=").append(String.join(",", bounded));
        }
        if (reason.length() > MAX_REASON) {
            reason.setLength(MAX_REASON);
        }
        return new HookVerdict(HookVerdict.ALLOW, reason.toString());
    }

    static String text(JsonNode payload, String field, int max) {
        JsonNode value = payload == null ? null : payload.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()
                || value.asText().length() > max) {
            throw new IllegalArgumentException(field + " must be a non-blank string within " + max);
        }
        return value.asText();
    }

    static boolean bool(JsonNode payload, String field) {
        JsonNode value = payload == null ? null : payload.get(field);
        if (value == null || !value.isBoolean()) {
            throw new IllegalArgumentException(field + " must be boolean");
        }
        return value.asBoolean();
    }

    static int integer(JsonNode payload, String field) {
        JsonNode value = payload == null ? null : payload.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        return value.asInt();
    }

    static List<String> strings(JsonNode payload, String field, int maxItems) {
        JsonNode value = payload == null ? null : payload.get(field);
        if (value == null || !value.isArray()) {
            throw new IllegalArgumentException(field + " must be an array");
        }
        if (value.size() > maxItems) {
            throw new IllegalArgumentException(field + " has too many items");
        }
        List<String> values = new ArrayList<>(value.size());
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank() || item.asText().length() > MAX_REF) {
                throw new IllegalArgumentException(field + " contains an invalid item");
            }
            values.add(item.asText());
        }
        return List.copyOf(values);
    }

    static List<String> uniqueLower(List<String> values) {
        Set<String> result = new LinkedHashSet<>();
        for (String value : values) {
            result.add(value.toLowerCase(Locale.ROOT));
        }
        return List.copyOf(result);
    }
}
