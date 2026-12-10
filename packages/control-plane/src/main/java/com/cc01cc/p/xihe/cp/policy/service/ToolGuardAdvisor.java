package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookInvocation;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * task-1912: tool-surface advice. Never narrows, installs or invokes a tool.
 *
 * <p>A workspace surface that exposes tools outside the declared allow-list recommends
 * {@code narrow}; a repeated call history recommends {@code reorder}; an empty surface remains
 * {@code retain}. Invalid facts and foreign events answer {@code ask}.</p>
 */
@Service
public class ToolGuardAdvisor implements HookAdvisor {

    public static final String KIND = "tool-guard";

    private static final Logger logger = LoggerFactory.getLogger(ToolGuardAdvisor.class);

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public HookVerdict advise(HookInvocation invocation) {
        if (invocation == null
                || !ContextGuardAdvisor.TOOL_ASSEMBLED.equals(invocation.actionClass())) {
            return HookVerdict.ask("tool guard requires tool.surface.assembled");
        }
        try {
            ToolFact fact = parseTool(invocation.payload());
            Set<String> outside = new LinkedHashSet<>(
                    ContextGuardAdvisor.uniqueLower(fact.availableTools()));
            outside.removeAll(ContextGuardAdvisor.uniqueLower(fact.allowedTools()));
            if ("workspace".equals(fact.toolMode()) && !outside.isEmpty()) {
                return ContextGuardAdvisor.verdict("narrow",
                        "surface contains tools outside the allow-list", fact.refs());
            }
            List<String> history = ContextGuardAdvisor.uniqueLower(fact.callHistory());
            if (history.size() < fact.callHistory().size()) {
                return ContextGuardAdvisor.verdict("reorder",
                        "a tool is repeated in call history", fact.refs());
            }
            return ContextGuardAdvisor.verdict("retain", "surface is within its declared set",
                    fact.refs());
        } catch (RuntimeException refused) {
            logger.warn("[LIFECYCLE] service=cp event=tool_guard_input_refused reason={}",
                    refused.getMessage());
            return HookVerdict.ask("tool guard input is invalid");
        }
    }

    /** Parsed tool fact. {@code toolMode} is the closed run vocabulary. */
    record ToolFact(String runId, String sessionId, String toolMode, String taskSummary,
                    List<String> availableTools, List<String> callHistory,
                    List<String> allowedTools, List<String> refs) {
    }

    static ToolFact parseTool(JsonNode payload) {
        String runId = ContextGuardAdvisor.text(payload, "runId", 100);
        String sessionId = ContextGuardAdvisor.text(payload, "sessionId", 100);
        String toolMode = ContextGuardAdvisor.text(payload, "toolMode", 32);
        if (!"none".equals(toolMode) && !"workspace".equals(toolMode)) {
            throw new IllegalArgumentException("toolMode is not in the closed vocabulary");
        }
        String taskSummary = ContextGuardAdvisor.text(payload, "taskSummary",
                ContextGuardAdvisor.MAX_REASON);
        return new ToolFact(runId, sessionId, toolMode, taskSummary,
                ContextGuardAdvisor.strings(payload, "availableTools",
                        ContextGuardAdvisor.MAX_LIST),
                ContextGuardAdvisor.strings(payload, "callHistory",
                        ContextGuardAdvisor.MAX_LIST),
                ContextGuardAdvisor.strings(payload, "allowedTools",
                        ContextGuardAdvisor.MAX_LIST),
                ContextGuardAdvisor.strings(payload, "refs", ContextGuardAdvisor.MAX_LIST));
    }
}
