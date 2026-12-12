package com.cc01cc.p.xihe.cp.support;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import java.sql.SQLException;
import java.util.List;

public final class TestWorkspaceCleanup {
    private static final int MAX_RETRIES = 2;
    private static final long[] BACKOFF_MS = {50L, 150L};
    private static final List<String> TABLES_IN_ORDER = List.of("chat_runs", "sessions");
    private TestWorkspaceCleanup() {
    }
    public static void deleteWorkspaceData(JdbcTemplate jdbc, String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return;
        }
        for (String table : TABLES_IN_ORDER) {
            executeWithDeadlockRetry(jdbc,
                    "DELETE FROM " + table
                            + " WHERE workspace_id IS NOT DISTINCT FROM CAST(? AS UUID)",
                    workspaceId);
        }
    }
    public static void deleteWorkspace(JdbcTemplate jdbc, Object workspaceId) {
        if (workspaceId == null) {
            return;
        }
        executeWithDeadlockRetry(jdbc,
                "UPDATE workspaces SET default_working_root_id = NULL "
                        + "WHERE id IS NOT DISTINCT FROM CAST(? AS UUID)",
                workspaceId);
        executeWithDeadlockRetry(jdbc,
                "DELETE FROM workspace_roots "
                        + "WHERE workspace_id IS NOT DISTINCT FROM CAST(? AS UUID)",
                workspaceId);
        executeWithDeadlockRetry(jdbc,
                "DELETE FROM workspaces WHERE id IS NOT DISTINCT FROM CAST(? AS UUID)",
                workspaceId);
    }
    public static void executeWithDeadlockRetry(JdbcTemplate jdbc, String sql, Object... args) {
        DataAccessException last = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            try {
                jdbc.update(sql, args);
                return;
            } catch (DataAccessException failure) {
                last = failure;
                if (!isDeadlock(failure) || attempt == MAX_RETRIES) {
                    throw failure;
                }
                backoff(attempt, failure);
            }
        }
        throw last;
    }
    private static boolean isDeadlock(DataAccessException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && "40P01".equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }
    private static void backoff(int attempt, DataAccessException failure) {
        long millis = BACKOFF_MS[Math.min(attempt, BACKOFF_MS.length - 1)];
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw failure;
        }
    }
}
