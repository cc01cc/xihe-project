package com.cc01cc.p.xihe.cp.chat.spawn;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

/**
 * task-1889: a target-side refusal, carrying the audit detail across the transaction boundary.
 *
 * <p>The authoritative check runs inside {@code createSpawnFromParent}'s transaction. Writing the
 * durable row there would roll it back, so the refusal carries the JSON detail out to
 * {@code AgentSpawnExecutionService}, the first point outside that transaction. The detail carries
 * ids and the reason only — never the prompt or tool arguments.</p>
 */
public class AgentTargetRefusedException extends CpApiException {

    private final String auditDetail;
    private final String auditActorUserId;
    private final String auditWorkspaceId;
    private final String auditResourceId;

    AgentTargetRefusedException(String code, String message, String auditDetail) {
        this(code, message, auditDetail, null, null, null);
    }

    AgentTargetRefusedException(String code, String message, String auditDetail,
                                String auditActorUserId, String auditWorkspaceId,
                                String auditResourceId) {
        super(HttpStatus.CONFLICT, code, message);
        this.auditDetail = auditDetail;
        this.auditActorUserId = auditActorUserId;
        this.auditWorkspaceId = auditWorkspaceId;
        this.auditResourceId = auditResourceId;
    }

    /** {@code null} for the pre-approval mirror, which writes its own durable row before throwing. */
    public String auditDetail() {
        return auditDetail;
    }

    /** Carried with the exception so the outer frame writes the row to the right session/actor. */
    public String auditActorUserId() {
        return auditActorUserId;
    }

    public String auditWorkspaceId() {
        return auditWorkspaceId;
    }

    public String auditResourceId() {
        return auditResourceId;
    }
}
