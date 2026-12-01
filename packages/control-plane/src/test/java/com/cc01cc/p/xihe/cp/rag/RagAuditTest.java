package com.cc01cc.p.xihe.cp.rag;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagAuditTest {

    @Test
    void successAuditCarriesOnlyCountsIdentityAndOutcome() {
        AuditLogger logger = mock(AuditLogger.class);
        RagAudit audit = new RagAudit(logger, mock(PlatformTransactionManager.class));
        UUID user = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        UUID doc = UUID.randomUUID();

        audit.success(user, workspace, RagDataService.AUDIT_INGEST, doc, 7, null);

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(logger).recordDurableChange(
                eq(user.toString()), eq(workspace.toString()), eq(RagDataService.AUDIT_INGEST),
                eq("rag"), eq(doc.toString()), detail.capture());
        assertTrue(detail.getValue().contains("outcome=success"));
        assertTrue(detail.getValue().contains("chunks=7"));
        assertFalse(detail.getValue().toLowerCase().contains("content"));
        assertFalse(detail.getValue().toLowerCase().contains("vector"));
        assertFalse(detail.getValue().toLowerCase().contains("secret"));
    }

    @Test
    void failureUsesAnIndependentTransaction() {
        AuditLogger logger = mock(AuditLogger.class);
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        TransactionStatus status = mock(TransactionStatus.class);
        when(manager.getTransaction(any())).thenReturn(status);
        RagAudit audit = new RagAudit(logger, manager);

        audit.failure(UUID.randomUUID(), UUID.randomUUID(), RagDataService.AUDIT_SEARCH,
                null, null, 0);

        verify(manager).getTransaction(any(TransactionDefinition.class));
        verify(logger).recordDurableChange(any(), any(), any(), any(), any(), any());
    }
}
