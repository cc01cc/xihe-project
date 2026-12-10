package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.chat.entity.SessionForkRequest;
import com.cc01cc.p.xihe.cp.chat.repository.SessionForkRequestRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.IOException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

class SessionForkRecoveryServiceIntegrationTest extends AbstractIntegrationTest {

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private SessionForkRecoveryService recoveryService;
    @Autowired private SessionForkRequestRepository forkRequestRepository;
    @MockitoSpyBean private ChatAttachmentService attachmentSpy;

    @AfterEach
    void restoreRealCleanup() throws IOException {
        doCallRealMethod().when(attachmentSpy).deleteForkNamespaceStrict(anyString());
    }

    @Test
    void startupScanDrainsCleanupPendingToRetryableWithoutReplay() throws Exception {
        UUID childId = UUID.randomUUID();
        insertCleanupPendingRow(childId, "recovery-drain-" + UUID.randomUUID());

        recoveryService.recoverOnStartup();

        SessionForkRequest request = forkRequestRepository.findById(childId).orElseThrow();
        assertEquals(SessionForkRequest.RETRYABLE, request.getState());
        assertNull(request.getLastErrorCode());
        assertEquals(0, jdbcTemplate.queryForObject(
                        "select count(*) from sessions where id = ?", Integer.class, childId),
                "the startup scan cleans only; it must never replay a fork");
        assertEquals(0, jdbcTemplate.queryForObject(
                        "select count(*) from session_fork_requests "
                                + "where child_session_id = ? and state = ?",
                        Integer.class, childId, SessionForkRequest.CLEANUP_PENDING));
    }

    @Test
    void startupScanKeepsCleanupPendingWhenCleanupStillFails() throws Exception {
        UUID childId = UUID.randomUUID();
        doThrow(new IOException("injected cleanup failure"))
                .when(attachmentSpy).deleteForkNamespaceStrict(anyString());
        insertCleanupPendingRow(childId, "recovery-pending-" + UUID.randomUUID());

        recoveryService.recoverOnStartup();

        SessionForkRequest request = forkRequestRepository.findById(childId).orElseThrow();
        assertEquals(SessionForkRequest.CLEANUP_PENDING, request.getState());
        assertEquals("FORK_CLEANUP_FAILED", request.getLastErrorCode());
        assertEquals(0, jdbcTemplate.queryForObject(
                "select count(*) from sessions where id = ?", Integer.class, childId),
                "a pending cleanup must keep its child Session invisible");
    }

    private void insertCleanupPendingRow(UUID childId, String idempotencyKey) {
        jdbcTemplate.update(
                "insert into session_fork_requests "
                        + "(child_session_id, source_session_id, idempotency_key, request_hash, state, "
                        + "cleanup_ref, created_at, updated_at) "
                        + "values (?, ?, ?, ?, ?, ?, "
                        + "now() - interval '10 minutes', now() - interval '10 minutes')",
                childId, UUID.randomUUID(), idempotencyKey, "a".repeat(64),
                SessionForkRequest.CLEANUP_PENDING, childId.toString());
    }
}
