package com.cc01cc.p.xihe.cp.rag;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class RagWorkspaceTransactionTest {

    @Test
    void missingWorkspaceFailsClosedBeforeAnyConnectionIsOpened() {
        RagWorkspaceTransaction transactions = new RagWorkspaceTransaction(
                mock(JdbcTemplate.class), mock(PlatformTransactionManager.class));

        CpApiException failure = assertThrows(CpApiException.class,
                () -> transactions.execute(null, jdbc -> "unreachable"));

        assertEquals("WORKSPACE_CONTEXT_REQUIRED", failure.getCode());
    }
}
