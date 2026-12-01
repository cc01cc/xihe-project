package com.cc01cc.p.xihe.cp.rag;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/**
 * Durable RAG operation audit.
 *
 * <p>Success rows join the data transaction, so a committed ingest/search/
 * stats/delete always has its matching audit row. A failure after rollback is
 * written in a separate transaction, otherwise it would be rolled back with
 * the failed operation.</p>
 */
@Component
public class RagAudit {

    private static final Logger logger = LoggerFactory.getLogger(RagAudit.class);
    private static final String RESOURCE_TYPE = "rag";

    private final AuditLogger audit;
    private final TransactionTemplate failureTransactions;

    public RagAudit(AuditLogger audit, PlatformTransactionManager transactionManager) {
        this.audit = audit;
        this.failureTransactions = new TransactionTemplate(transactionManager);
        this.failureTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void success(UUID actor, UUID workspace, String action, UUID docId,
                        Integer chunks, Integer hits) {
        record(actor, workspace, action, docId, chunks, hits, "success");
    }

    public void failure(UUID actor, UUID workspace, String action, UUID docId,
                        Integer chunks, Integer hits) {
        try {
            failureTransactions.executeWithoutResult(status ->
                    record(actor, workspace, action, docId, chunks, hits, "failure"));
        } catch (RuntimeException auditFailure) {
            // Never replace the operation's real error with an audit outage.
            logger.warn("RAG failure audit unavailable action={} errorType={}",
                    action, auditFailure.getClass().getSimpleName());
        }
    }

    private void record(UUID actor, UUID workspace, String action, UUID docId,
                        Integer chunks, Integer hits, String outcome) {
        String detail = "outcome=" + outcome
                + ";docId=" + value(docId)
                + ";chunks=" + value(chunks)
                + ";hits=" + value(hits);
        audit.recordDurableChange(
                actor == null ? null : actor.toString(),
                workspace == null ? null : workspace.toString(),
                action,
                RESOURCE_TYPE,
                docId == null ? null : docId.toString(),
                detail);
    }

    private static String value(Object value) {
        return value == null ? "none" : AuditLogger.escapeField(String.valueOf(value));
    }
}
