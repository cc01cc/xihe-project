package com.cc01cc.p.xihe.cp.rag;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/**
 * Every RAG statement runs behind both checks: the caller supplies a concrete
 * workspace, and the transaction starts with {@code app.workspace_id}. The
 * RLS policy therefore has one value source instead of trusting SQL filters.
 */
@Component
public class RagWorkspaceTransaction {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public RagWorkspaceTransaction(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public <T> T execute(UUID workspaceId, JdbcWork<T> work) {
        if (workspaceId == null) {
            throw new RagProblem(org.springframework.http.HttpStatus.CONFLICT,
                    "WORKSPACE_CONTEXT_REQUIRED", "Workspace context is required");
        }
        return transactions.execute(status -> {
            jdbc.queryForObject(
                    "SELECT set_config('app.workspace_id', ?, true)",
                    String.class,
                    workspaceId.toString());
            return work.run(jdbc);
        });
    }

    @FunctionalInterface
    public interface JdbcWork<T> {
        T run(JdbcTemplate jdbc);
    }
}
