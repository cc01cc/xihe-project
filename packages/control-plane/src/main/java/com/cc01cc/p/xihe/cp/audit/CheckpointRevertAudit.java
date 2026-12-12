package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.util.AuditFailOpenMetricSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class CheckpointRevertAudit implements AuditFailOpenMetricSource {
    public static final String ACTION = "run_checkpoint.reverted";
    public static final String RESOURCE_TYPE = "run_checkpoint";
    public static final String RESULT_SKIPPED = "skipped";
    public static final String RESULT_FAILED = "failed";
    private static final Logger logger = LoggerFactory.getLogger(CheckpointRevertAudit.class);
    private final AuditLogger audit;
    private final TransactionTemplate auditTransaction;
    private final AtomicLong failures = new AtomicLong();
    @org.springframework.beans.factory.annotation.Autowired
    public CheckpointRevertAudit(AuditLogger audit, PlatformTransactionManager transactions) {
        this(audit, SessionSnapshotAudit.independentTransaction(transactions));
    }
    CheckpointRevertAudit(AuditLogger audit, TransactionTemplate auditTransaction) {
        this.audit = audit;
        this.auditTransaction = auditTransaction;
    }
    public void reverted(String actorUserId, String workspaceId, String checkpointId, String result,
            String sliceRef, int restored, int deleted, int failed, int attempt) {
        if (checkpointId == null || checkpointId.isBlank()) {
            long count = failures.incrementAndGet();
            logger.warn("[AUDIT] event=checkpoint_revert_audit_skipped_missing_checkpoint "
                    + "workspaceId={} result={} failures={}", workspaceId, result, count);
            return;
        }
        String detail = "result=" + result
                + "; sliceRef=" + escapeField(sliceRef)
                + "; restored=" + restored
                + "; deleted=" + deleted
                + "; failed=" + failed
                + "; attempt=" + attempt;
        try {
            auditTransaction.executeWithoutResult(status -> audit.recordDurableChange(
                    actorUserId, workspaceId, ACTION, RESOURCE_TYPE, checkpointId, detail));
        } catch (RuntimeException failure) {
            long count = failures.incrementAndGet();
            logger.warn("[AUDIT] event=checkpoint_revert_audit_failed (fail-open, revert already applied) "
                    + "workspaceId={} checkpointId={} action={} failures={} cause={}",
                    workspaceId, checkpointId, ACTION, count, failure.toString());
        }
    }
    public long failureCount() {
        return failures.get();
    }
    @Override
    public String auditFailOpenComponent() {
        return "checkpoint_revert";
    }
    @Override
    public long auditFailOpenFailureCount() {
        return failureCount();
    }
    static String escapeField(String value) {
        return AuditLogger.escapeField(value);
    }
}
