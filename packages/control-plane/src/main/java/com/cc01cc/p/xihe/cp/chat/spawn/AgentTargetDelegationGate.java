package com.cc01cc.p.xihe.cp.chat.spawn;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * task-1889: the one target-side delegation consent gate.
 *
 * <p>The caller's {@code SPAWN_AGENT} grant answers "may this caller spawn?". This component
 * answers the independent, target-owned question "may this Agent be named as a spawn target?". A
 * refusal is therefore never folded into the caller's grant path, and a target cannot widen its
 * own authority by agreeing.</p>
 *
 * <p>The check runs before approval parking: a refused target leaves no approval row, no child
 * session and no child run. The durable {@code agent_spawn_refused} row is the only write. It
 * records the target-side reason and the target principal id, never the prompt or tool arguments.</p>
 */
@Component
public class AgentTargetDelegationGate {

    /** The stable wire/audit code for a target-side refusal, distinct from {@code CLONE_REQUIRED}. */
    public static final String TARGET_REFUSED = "TARGET_REFUSED";
    private static final String AUDIT_ACTION = "agent_spawn_refused";
    private static final String AUDIT_RESOURCE_TYPE = "chat_session";

    private final AgentPrincipalRepository principals;
    private final AuditLogger audit;
    private final ObjectMapper objectMapper;

    public AgentTargetDelegationGate(AgentPrincipalRepository principals, AuditLogger audit,
                                     ObjectMapper objectMapper) {
        this.principals = principals;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    /**
     * Refuse when the named target has explicitly opted out. No target is self-derivation, not
     * target-side delegation, so the self path is untouched.
     */
    public void requireTargetAccepts(String targetPrincipalId, String userId, String workspaceId,
                                     String parentSessionId, String parentRunId, String parentToolCallId,
                                     String callerPrincipalId) {
        requireTargetAccepts(targetPrincipalId, userId, workspaceId, parentSessionId, parentRunId,
                parentToolCallId, callerPrincipalId, true);
    }

    /**
     * The authoritative in-transaction variant. It refuses but never writes the audit row itself:
     * that transaction rolls back and would erase the row. The caller carries the refusal to
     * {@code AgentSpawnExecutionService}, outside the transaction, where one durable row is
     * written.
     */
    public void requireTargetAcceptsWithoutAudit(String targetPrincipalId, String userId,
                                                 String workspaceId, String parentSessionId,
                                                 String parentRunId, String parentToolCallId,
                                                 String callerPrincipalId) {
        requireTargetAccepts(targetPrincipalId, userId, workspaceId, parentSessionId, parentRunId,
                parentToolCallId, callerPrincipalId, false);
    }

    private void requireTargetAccepts(String targetPrincipalId, String userId, String workspaceId,
                                      String parentSessionId, String parentRunId, String parentToolCallId,
                                      String callerPrincipalId, boolean writeAudit) {
        if (targetPrincipalId == null || targetPrincipalId.isBlank()) {
            return;
        }
        UUID targetId = parseTarget(targetPrincipalId);
        AgentPrincipal target = principals.findById(targetId).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found"));
        if (target.isAcceptsDelegation()) {
            return;
        }
        if (writeAudit) {
            recordRefusal(targetId, userId, workspaceId, parentSessionId, parentRunId, parentToolCallId,
                    callerPrincipalId);
            throw new AgentTargetRefusedException(TARGET_REFUSED,
                    "The target Agent does not accept delegation", null,
                    userId, workspaceId, parentSessionId);
        }
        throw refusedWithDetail(targetId, userId, workspaceId, parentSessionId, parentRunId,
                parentToolCallId, callerPrincipalId);
    }

    private ObjectNode refusalDetail(UUID targetId, String parentSessionId, String parentRunId,
                                     String parentToolCallId, String callerPrincipalId) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("reason", "target_refused");
        detail.put("phase", "precheck");
        detail.put("errorCode", TARGET_REFUSED);
        detail.put("targetPrincipalId", targetId.toString());
        detail.put("callerPrincipalId", callerPrincipalId);
        detail.put("parentSessionId", parentSessionId);
        detail.put("parentRunId", parentRunId);
        detail.put("parentToolCallId", parentToolCallId);
        return detail;
    }

    private void recordRefusal(UUID targetId, String userId, String workspaceId,
                               String parentSessionId, String parentRunId, String parentToolCallId,
                               String callerPrincipalId) {
        ObjectNode detail = refusalDetail(targetId, parentSessionId, parentRunId, parentToolCallId,
                callerPrincipalId);
        audit.recordDurableChange(userId, workspaceId, AUDIT_ACTION, AUDIT_RESOURCE_TYPE,
                parentSessionId, detail.toString());
    }

    private AgentTargetRefusedException refusedWithDetail(UUID targetId, String userId,
                                                          String workspaceId, String parentSessionId,
                                                          String parentRunId, String parentToolCallId,
                                                          String callerPrincipalId) {
        ObjectNode detail = refusalDetail(targetId, parentSessionId, parentRunId, parentToolCallId,
                callerPrincipalId);
        return new AgentTargetRefusedException(TARGET_REFUSED,
                "The target Agent does not accept delegation", detail.toString(),
                userId, workspaceId, parentSessionId);
    }

    private static UUID parseTarget(String targetPrincipalId) {
        try {
            return UUID.fromString(targetPrincipalId.trim());
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "SPAWN_ARGUMENTS_INVALID",
                    "Target principal must be a UUID");
        }
    }
}
