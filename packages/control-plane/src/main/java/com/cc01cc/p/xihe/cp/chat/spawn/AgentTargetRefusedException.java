package com.cc01cc.p.xihe.cp.chat.spawn;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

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
    public String auditDetail() {
        return auditDetail;
    }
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
