package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.Session;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * task-1880: the one writer of the spawn audit rows (success and refusal).
 *
 * <p>Both shapes carry the same five context fields — {@code targetSessionId}, {@code contextMode},
 * {@code contextRefs}, {@code snapshotId}, {@code injectedAmount} — so an operator can answer
 * "was this a reuse and what did it inject" from the audit stream alone. The prompt body never
 * appears here.</p>
 */
@Component
public class SpawnAuditWriter {

    private final ObjectMapper objectMapper;
    private final AuditLogger auditLogger;

    public SpawnAuditWriter(ObjectMapper objectMapper, AuditLogger auditLogger) {
        this.objectMapper = objectMapper;
        this.auditLogger = auditLogger;
    }

    /** Refusal audit; written inside the caller's transaction (or after it for budget refusals). */
    public void refused(ChatRun parentRun, SpawnAgents.SpawnArguments arguments, String reason) {
        ObjectNode detail = contextDetail(parentRun, arguments, 0);
        detail.put("reason", reason);
        auditLogger.recordDurableChange(parentRun.getUserId(), parentRun.getWorkspaceId(),
                "agent_spawn_refused", "chat_run", parentRun.getId().toString(), detail.toString());
    }

    /** Success audit for a freshly created child or a reused target Session. */
    public void created(ChatRun parentRun, Session parentSession, Session childSession, ChatRun childRun,
                        String childAgentPrincipalId, SpawnAgents.SpawnArguments arguments,
                        String approvalGrantId, int injectedAmount) {
        ObjectNode detail = contextDetail(parentRun, arguments, injectedAmount);
        detail.put("authorizationAction", "SPAWN_AGENT");
        detail.put("parentSessionId", parentSession.getId().toString());
        detail.put("childSessionId", childSession.getId().toString());
        detail.put("childRunId", childRun.getId().toString());
        detail.put("agentPrincipalId", childAgentPrincipalId);
        detail.put("reusedSession", arguments.targetSessionId() != null);
        if (approvalGrantId != null) {
            detail.put("approvalRequestId", approvalGrantId);
        }
        auditLogger.recordDurableChange(parentRun.getUserId(), parentRun.getWorkspaceId(),
                "agent_spawn_created", "chat_session", childSession.getId().toString(), detail.toString());
    }

    private ObjectNode contextDetail(ChatRun parentRun, SpawnAgents.SpawnArguments arguments,
                                     int injectedAmount) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("authorizationAction", "SPAWN_AGENT");
        detail.put("parentSessionId", parentRun.getSessionId());
        detail.put("parentRunId", parentRun.getId().toString());
        detail.put("contextMode", arguments.contextMode());
        if (arguments.targetSessionId() != null) {
            detail.put("targetSessionId", arguments.targetSessionId());
        } else {
            detail.putNull("targetSessionId");
        }
        if (arguments.snapshotId() != null) {
            detail.put("snapshotId", arguments.snapshotId());
        } else {
            detail.putNull("snapshotId");
        }
        tools.jackson.databind.node.ArrayNode refs = detail.putArray("contextRefs");
        arguments.contextRefs().forEach(refs::add);
        detail.put("injectedAmount", injectedAmount);
        return detail;
    }

}
