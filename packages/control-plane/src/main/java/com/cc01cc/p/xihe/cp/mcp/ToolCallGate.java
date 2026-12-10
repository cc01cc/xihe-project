package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.policy.ToolDescriptorModel;
import com.cc01cc.p.xihe.cp.chat.service.SessionGrantService;

import java.util.Optional;

/**
 * task-2207: the pre-dispatch decision shared by {@code tools/call}.
 *
 * <p>Order: descriptor disabled → Session grant → effective defaults. The first refusal wins, and
 * the reason is an audit token, so "the UI says off" and "CP refused" are the same fact.</p>
 */
public final class ToolCallGate {

    public static final String REASON_DISABLED = "tool_disabled";
    public static final String REASON_GRANT = "session_grant_denied";
    public static final String REASON_UNREADABLE = "session_grant_unreadable";

    private final SessionToolGrantGate grantGate;
    private final ToolRuntimeSettings settings;

    public ToolCallGate(SessionToolGrantGate grantGate, ToolRuntimeSettings settings) {
        this.grantGate = grantGate;
        this.settings = settings;
    }

    /** {@code refusalReason == null} means "continue with {@code body}". */
    public record Decision(String refusalReason, String body) {
        public boolean refused() {
            return refusalReason != null;
        }
    }

    public Decision check(String wsId, String body, String toolName, String serverId,
                          String runId, String sessionId, String userId) {
        if (settings != null) {
            Optional<ToolDescriptorModel.ResolvedTool> tool =
                    settings.find(toolName, wsId, sessionId);
            if (tool.isPresent() && !tool.get().descriptor().enabled()) {
                return new Decision(REASON_DISABLED, body);
            }
        }
        if (grantGate != null) {
            Optional<SessionGrantService.GrantLimits> limits;
            try {
                limits = grantGate.limits(runId, sessionId);
            } catch (RuntimeException unreadableGrant) {
                return new Decision(REASON_UNREADABLE, body);
            }
            if (!grantGate.allows(wsId, limits, toolName, serverId)) {
                return new Decision(REASON_GRANT, body);
            }
        }
        String next = settings == null ? body
                : settings.applyDefaults(body, toolName, userId, wsId, sessionId);
        return new Decision(null, next);
    }
}
