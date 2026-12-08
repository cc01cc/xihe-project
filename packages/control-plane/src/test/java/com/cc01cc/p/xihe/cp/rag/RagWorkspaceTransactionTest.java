package com.cc01cc.p.xihe.cp.rag;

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

        RagProblem failure = assertThrows(RagProblem.class,
                () -> transactions.execute(null, jdbc -> "unreachable"));

        assertEquals("WORKSPACE_CONTEXT_REQUIRED", failure.getCode());
    }
}
