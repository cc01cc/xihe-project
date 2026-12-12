package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.util.AuditFailOpenMetricSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class SessionSnapshotAudit implements AuditFailOpenMetricSource {
    public static final String ACTION = "session.permissions_snapshot.frozen";
    public static final String ENFORCEMENT_NONE = "enforcement=none";
    public static final String SCOPE_GAP_NOTE = "路径级范围摘要待路径资源进入授权面后才有内容";
    private static final Logger logger = LoggerFactory.getLogger(SessionSnapshotAudit.class);
    private final AuditLogger audit;
    private final AuditSessionFacts sessionFacts;
    private final TransactionTemplate auditTransaction;
    private final AtomicLong failures = new AtomicLong();
    @org.springframework.beans.factory.annotation.Autowired
    public SessionSnapshotAudit(AuditLogger audit, AuditSessionFacts sessionFacts,
            PlatformTransactionManager transactions) {
        this(audit, sessionFacts, independentTransaction(transactions));
    }
    SessionSnapshotAudit(AuditLogger audit, AuditSessionFacts sessionFacts,
            TransactionTemplate auditTransaction) {
        this.audit = audit;
        this.sessionFacts = sessionFacts;
        this.auditTransaction = auditTransaction;
    }
    static TransactionTemplate independentTransaction(PlatformTransactionManager transactions) {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }
    public int auditPropagation() {
        return auditTransaction.getPropagationBehavior();
    }
    public void frozen(UUID sessionId, String workspaceId, String userId) {
        if (sessionId == null) {
            return;
        }
        writeQuietly(sessionId, workspaceId, userId);
    }
    public static String summary(String executionMode, int rootCount, String principalId) {
        return ENFORCEMENT_NONE
                + "; executionMode=" + (executionMode == null || executionMode.isBlank()
                        ? "unknown" : executionMode)
                + "; roots=" + rootCount
                + "; subject=" + (principalId == null || principalId.isBlank() ? "none" : principalId)
                + "; scope=none-path-level-pending"
                + "; note=" + SCOPE_GAP_NOTE;
    }
    public long failureCount() {
        return failures.get();
    }
    @Override
    public String auditFailOpenComponent() {
        return "session_snapshot";
    }
    @Override
    public long auditFailOpenFailureCount() {
        return failureCount();
    }
    private void writeQuietly(UUID sessionId, String workspaceId, String userId) {
        try {
            String executionMode = "unknown";
            int rootCount = 0;
            if (workspaceId != null && !workspaceId.isBlank()) {
                UUID workspaceUuid = workspaceUuid(workspaceId);
                if (workspaceUuid != null) {
                    AuditSessionFacts.Facts facts = sessionFacts.load(workspaceUuid).orElse(null);
                    if (facts != null) {
                        executionMode = facts.executionMode();
                        rootCount = facts.rootCount();
                    }
                }
            }
            String detail = summary(executionMode, rootCount, userId);
            String actor = userId;
            String sid = sessionId.toString();
            String wsId = workspaceId;
            auditTransaction.executeWithoutResult(status ->
                    audit.recordDurableChange(actor, wsId, ACTION, "session", sid, detail));
        } catch (RuntimeException failure) {
            recordFailure(failure, sessionId);
        }
    }
    private static UUID workspaceUuid(String workspaceId) {
        try {
            return UUID.fromString(workspaceId);
        } catch (IllegalArgumentException notAUuid) {
            return null;
        }
    }
    private void recordFailure(RuntimeException failure, UUID sessionId) {
        long count = failures.incrementAndGet();
        logger.warn("[AUDIT] snapshot audit failed (fail-open, session continues) session={} "
                + "action={} failures={} cause={}", sessionId, ACTION, count, failure.toString());
    }
}
