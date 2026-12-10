package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.chat.service.SessionGrantService;
import com.cc01cc.p.xihe.cp.tool.ToolSchemaBudget;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * task-2207: one place that applies the Session grant and the schema budget to a tool face.
 *
 * <p>Both {@code tools/list} and the guard fact use the same order — grant narrows, budget caps —
 * so "what the model was offered" and "what the reading says" cannot disagree.</p>
 */
public final class SessionToolFaceFilter {

    private final SessionToolGrantGate gate;
    private final ToolRuntimeSettings settings;
    private final ObjectMapper json;

    public SessionToolFaceFilter(SessionToolGrantGate gate, ToolRuntimeSettings settings,
                                 ObjectMapper json) {
        this.gate = gate;
        this.settings = settings;
        this.json = json;
    }

    public record Applied(List<Map<String, Object>> tools, ToolSchemaBudget.Reading reading,
                          boolean grantUnreadable) {
    }

    public Applied apply(String wsId, String runId, String sessionId, String userId,
                         List<Map<String, Object>> tools, Map<String, String> mapping) {
        List<Map<String, Object>> narrowed = tools;
        boolean unreadable = false;
        if (settings != null) {
            java.util.Set<String> disabled = settings.disabledIds(userId, wsId, sessionId);
            if (!disabled.isEmpty()) {
                narrowed = narrowed.stream()
                        .filter(tool -> !disabled.contains(String.valueOf(tool.get("name"))))
                        .toList();
            }
        }
        if (gate != null) {
            try {
                Optional<SessionGrantService.GrantLimits> limits = gate.limits(runId, sessionId);
                narrowed = gate.filter(wsId, limits, narrowed, mapping);
            } catch (RuntimeException failure) {
                // Fail closed: an unreadable grant is not "no grant".
                narrowed = List.of();
                unreadable = true;
            }
        }
        ToolSchemaBudget.Trimmed trimmed = ToolSchemaBudget.trim(narrowed, json);
        return new Applied(trimmed.tools(), trimmed.reading(), unreadable);
    }
}
