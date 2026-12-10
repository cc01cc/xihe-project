package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookInvocation;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * task-1912: skill-surface advice. Never binds, hides or recommends a skill for execution.
 *
 * <p>A skill already used in the run recommends {@code reorder}; an empty binding surface
 * recommends {@code recommend}; otherwise the set is {@code retain}. Invalid facts and foreign
 * events answer {@code ask}.</p>
 */
@Service
public class SkillGuardAdvisor implements HookAdvisor {

    public static final String KIND = "skill-guard";

    private static final Logger logger = LoggerFactory.getLogger(SkillGuardAdvisor.class);

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public HookVerdict advise(HookInvocation invocation) {
        if (invocation == null
                || !ContextGuardAdvisor.SKILL_ASSEMBLED.equals(invocation.actionClass())) {
            return HookVerdict.ask("skill guard requires skill.surface.assembled");
        }
        try {
            SkillFact fact = parseSkill(invocation.payload());
            if (!fact.hitRecords().isEmpty()) {
                return ContextGuardAdvisor.verdict("reorder",
                        "hit history should lead the listing", fact.refs());
            }
            if (fact.boundSkills().isEmpty()) {
                return ContextGuardAdvisor.verdict("recommend",
                        "surface has no bound skill", fact.refs());
            }
            return ContextGuardAdvisor.verdict("retain", "bound listing is unchanged",
                    fact.refs());
        } catch (RuntimeException refused) {
            logger.warn("[LIFECYCLE] service=cp event=skill_guard_input_refused reason={}",
                    refused.getMessage());
            return HookVerdict.ask("skill guard input is invalid");
        }
    }

    /** Parsed skill fact. */
    record SkillFact(String runId, String sessionId, String taskSummary, List<String> boundSkills,
                     List<String> hitRecords, List<String> refs) {
    }

    static SkillFact parseSkill(JsonNode payload) {
        String runId = ContextGuardAdvisor.text(payload, "runId", 100);
        String sessionId = ContextGuardAdvisor.text(payload, "sessionId", 100);
        String taskSummary = ContextGuardAdvisor.text(payload, "taskSummary",
                ContextGuardAdvisor.MAX_REASON);
        return new SkillFact(runId, sessionId, taskSummary,
                ContextGuardAdvisor.strings(payload, "boundSkills", ContextGuardAdvisor.MAX_LIST),
                ContextGuardAdvisor.strings(payload, "hitRecords", ContextGuardAdvisor.MAX_LIST),
                ContextGuardAdvisor.strings(payload, "refs", ContextGuardAdvisor.MAX_LIST));
    }
}
