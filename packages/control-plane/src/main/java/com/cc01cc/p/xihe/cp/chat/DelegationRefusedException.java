package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

public class DelegationRefusedException extends CpApiException {
    public static final String PHASE_PRECHECK = "precheck";
    public static final String PHASE_POST_APPROVAL = "post_approval";
    private final String auditDetail;
    private DelegationRefusedException(String code, String message, String auditDetail) {
        this(HttpStatus.CONFLICT, code, message, auditDetail);
    }
    private DelegationRefusedException(HttpStatus status, String code, String message, String auditDetail) {
        super(status, code, message);
        this.auditDetail = auditDetail;
    }
    public String auditDetail() {
        return auditDetail;
    }
    static DelegationRefusedException raw(HttpStatus status, String code, String message, String auditDetail) {
        return new DelegationRefusedException(status, code, message, auditDetail);
    }
    public static DelegationRefusedException disabled(DelegationAuditContext context, int depth, int maxDepth) {
        return disabled(context, DelegationAuditContext.PHASE_POST_APPROVAL, depth, maxDepth);
    }
    public static DelegationRefusedException disabled(DelegationAuditContext context, String phase,
                                                      int depth, int maxDepth) {
        return new DelegationRefusedException(ToolRefusalCodes.DELEGATION_LIMIT_EXCEEDED,
                ToolRefusalCodes.DELEGATION_LIMIT_EXCEEDED,
                context.toAuditDetail("delegation_disabled", phase, depth, maxDepth, 0, 0));
    }
    public static DelegationRefusedException refused(String reason, DelegationAuditContext context,
                                                    int depth, int maxDepth, int current, int maxCount) {
        return refused(reason, context, DelegationAuditContext.PHASE_POST_APPROVAL, depth, maxDepth,
                current, maxCount);
    }
    public static DelegationRefusedException refused(String reason, DelegationAuditContext context,
                                                    String phase, int depth, int maxDepth, int current,
                                                    int maxCount) {
        return new DelegationRefusedException(ToolRefusalCodes.DELEGATION_LIMIT_EXCEEDED,
                ToolRefusalCodes.DELEGATION_LIMIT_EXCEEDED,
                context.toAuditDetail(reason, phase, depth, maxDepth, current, maxCount));
    }
    public static DelegationRefusedException policyInvalid(String reason, DelegationAuditContext context,
                                                           String detail) {
        return policyInvalid(reason, context, DelegationAuditContext.PHASE_POST_APPROVAL, detail);
    }
    public static DelegationRefusedException policyInvalid(String reason, DelegationAuditContext context,
                                                           String phase, String detail) {
        return new DelegationRefusedException(ToolRefusalCodes.DELEGATION_POLICY_INVALID,
                ToolRefusalCodes.DELEGATION_POLICY_INVALID,
                context.toAuditDetail(reason, phase, -1, -1, -1, -1));
    }
    public record DelegationAuditContext(String rootSessionId, String parentSessionId, String parentRunId,
                                         String parentToolCallId, String agentPrincipalId) {
        public static final String PHASE_PRECHECK = DelegationRefusedException.PHASE_PRECHECK;
        public static final String PHASE_POST_APPROVAL = DelegationRefusedException.PHASE_POST_APPROVAL;
        String toAuditDetail(String reason, int depth, int maxDepth, int current, int maxCount) {
            return toAuditDetail(reason, PHASE_POST_APPROVAL, depth, maxDepth, current, maxCount);
        }
        String toAuditDetail(String reason, String phase, int depth, int maxDepth, int current, int maxCount) {
            StringBuilder json = new StringBuilder(224);
            json.append("{\"reason\":\"").append(reason).append('"');
            append(json, "phase", phase);
            append(json, "rootSessionId", rootSessionId);
            append(json, "parentSessionId", parentSessionId);
            append(json, "parentRunId", parentRunId);
            append(json, "parentToolCallId", parentToolCallId);
            append(json, "agentPrincipalId", agentPrincipalId);
            json.append(",\"depth\":").append(depth)
                    .append(",\"maxDepth\":").append(maxDepth)
                    .append(",\"current\":").append(current)
                    .append(",\"maxCount\":").append(maxCount)
                    .append('}');
            return json.toString();
        }
        private static void append(StringBuilder json, String key, String value) {
            json.append(",\"").append(key).append("\":");
            if (value == null) {
                json.append("null");
            } else {
                json.append('"').append(value).append('"');
            }
        }
    }
}
