package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionFollowUpItem;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FollowUpQueuePostgresIntegrationTest extends FollowUpQueuePostgresIntegrationTestBase {
    @Test
    void concurrentEnqueuesSerializeSequenceAndCapacity() throws Exception {
        Fixture fixture = fixture();
        activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        int requests = 6;
        ExecutorService executor = Executors.newFixedThreadPool(requests);
        CountDownLatch ready = new CountDownLatch(requests);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<FollowUpQueueService.EnqueueResult>> futures = new ArrayList<>(requests);
        try {
            for (int i = 0; i < requests; i++) {
                int sequence = i;
                futures.add(executor.submit(() -> {
                    TenantContext.setUserId(fixture.userId());
                    TenantContext.setWorkspaceId(fixture.workspaceId());
                    ready.countDown();
                    try {
                        if (!start.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Concurrent enqueue start gate timed out");
                        }
                        return queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                                "concurrent-" + sequence, new FollowUpCreateRequest(
                                        "follow-up " + sequence, List.of(), branchId, null, null, null));
                    } finally {
                        TenantContext.clear();
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS), "all enqueue workers should reach the start gate");
            start.countDown();
            int accepted = 0;
            int full = 0;
            for (Future<FollowUpQueueService.EnqueueResult> future : futures) {
                try {
                    assertTrue(future.get(20, TimeUnit.SECONDS).snapshot().outstandingCount() <= 5);
                    accepted++;
                } catch (ExecutionException failure) {
                    if (failure.getCause() instanceof CpApiException apiError
                            && "FOLLOW_UP_QUEUE_FULL".equals(apiError.getCode())) {
                        full++;
                    } else {
                        throw failure;
                    }
                }
            }
            assertEquals(5, accepted);
            assertEquals(1, full);
            List<com.cc01cc.p.xihe.cp.chat.entity.SessionFollowUpItem> rows = followUpItemRepository
                    .findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                            fixture.sessionId(), SessionFollowUpItemRepository.OUTSTANDING_STATUSES);
            assertEquals(5, rows.size());
            assertEquals(List.of(1L, 2L, 3L, 4L, 5L), rows.stream()
                    .map(com.cc01cc.p.xihe.cp.chat.entity.SessionFollowUpItem::getQueueSequence).toList());
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void terminalQueueSettlementRollsBackWithTheParentRunTransaction() {
        Fixture fixture = fixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        TenantContext.setUserId(fixture.userId());
        TenantContext.setWorkspaceId(fixture.workspaceId());
        try {
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "terminal-rollback", new FollowUpCreateRequest(
                            "follow-up after parent", List.of(), branchId, null, null, null));
        } finally {
            TenantContext.clear();
        }
        String runId = parentRunId;
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        assertThrows(RollbackProbe.class, () -> transaction.executeWithoutResult(status -> {
            sessionRepository.findByIdForUpdate(UUID.fromString(fixture.sessionId())).orElseThrow();
            ChatRun parent = chatRunRepository.findByIdForUpdate(UUID.fromString(runId)).orElseThrow();
            parent.setStatus("succeeded");
            chatRunRepository.saveAndFlush(parent);
            queueService.settleTerminal(fixture.sessionId(), runId, "succeeded");
            throw new RollbackProbe();
        }));
        assertEquals("running", chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow().getStatus());
        var item = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                fixture.sessionId(), "terminal-rollback").orElseThrow();
        assertEquals("queued", item.getStatus());
    }

    @Test
    void childAdmissionRollbackRemovesChatRunAndMessageAndKeepsQueueItemQueued() {
        Fixture fixture = boundFixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        withTenant(fixture, () -> queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                "atomic-child-admission", new FollowUpCreateRequest(
                        "follow-up after parent", List.of(), branchId, null, null, null)));
        ChatRun parent = chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow();
        parent.setStatus("succeeded");
        chatRunRepository.saveAndFlush(parent);
        var queued = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                fixture.sessionId(), "atomic-child-admission").orElseThrow();
        String childRunId = UUID.randomUUID().toString();
        AtomicReference<UUID> childMessageId = new AtomicReference<>();
        assertThrows(RollbackProbe.class, () -> queueService.admitHead(fixture.sessionId(), context -> {
            Session session = context.session();
            var item = context.item();
            ChatSubmissionService.Submission created = chatSubmissionService.createFollowUp(
                    childRunId, fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    item.getBranchId().toString(), item.getIdempotencyKey(), "child-request-hash",
                    "test-provider", "test-model", item.getToolMode(),
                    session.getProviderConnectionId(), session.getConnectionRevision(),
                    "follow-up-test-lease", UUID.randomUUID().toString(), item.getContent(), "[]",
                    context.attachments().fileIds(), null);
            childMessageId.set(created.userMessage().getId());
            assertTrue(chatRunRepository.findById(UUID.fromString(childRunId)).isPresent());
            assertTrue(messageRepository.findById(childMessageId.get()).isPresent());
            throw new RollbackProbe();
        }));
        assertTrue(childMessageId.get() != null, "the real child admission callback must write a Message first");
        assertTrue(chatRunRepository.findById(UUID.fromString(childRunId)).isEmpty());
        assertTrue(messageRepository.findById(childMessageId.get()).isEmpty());
        var afterRollback = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                fixture.sessionId(), "atomic-child-admission").orElseThrow();
        assertEquals(queued.getId(), afterRollback.getId());
        assertEquals("queued", afterRollback.getStatus());
        assertEquals("follow-up after parent", afterRollback.getContent());
        assertNull(afterRollback.getChildRunId());
        assertNull(afterRollback.getChildMessageId());
        assertNull(afterRollback.getAdmittedAt());
    }

    @Test
    void ordinaryChatSubmissionIsRejectedWhileFollowUpIsOutstanding() {
        Fixture fixture = boundFixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        String queueKey = "normal-chat-gate";
        withTenant(fixture, () -> queueService.enqueue(
                fixture.sessionId(), fixture.userId(), fixture.workspaceId(), queueKey,
                new FollowUpCreateRequest("queued before normal Chat", List.of(), branchId,
                        null, null, null)));
        ChatRun parent = chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow();
        parent.setStatus("succeeded");
        chatRunRepository.saveAndFlush(parent);
        String rejectedRunId = UUID.randomUUID().toString();
        CpApiException error = assertThrows(CpApiException.class, () -> chatSubmissionService.create(
                rejectedRunId, fixture.sessionId(), fixture.userId(), fixture.workspaceId(), branchId,
                "normal-chat-idem", "normal-chat-hash",
                "test-provider", "test-model", "none", null, null, "normal-chat-lease",
                UUID.randomUUID().toString(), "ordinary message", "[]", List.of()));
        assertEquals("FOLLOW_UP_QUEUE_NOT_EMPTY", error.getCode());
        assertTrue(chatRunRepository.findById(UUID.fromString(rejectedRunId)).isEmpty());
        assertTrue(messageRepository.findBySessionIdOrderByCreatedAtAsc(fixture.sessionId()).isEmpty());
        var queued = followUpItemRepository.findBySessionIdAndIdempotencyKey(fixture.sessionId(), queueKey)
                .orElseThrow();
        assertEquals("queued", queued.getStatus());
        assertEquals("queued before normal Chat", queued.getContent());
    }

    @Test
    void withdrawWinsWhenItHoldsTheSessionLockBeforeAdmission() throws Exception {
        RaceFixture race = raceFixture("withdraw-first");
        CountDownLatch withdrawHeld = new CountDownLatch(1);
        CountDownLatch releaseWithdraw = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        Future<?> holder = executor.submit(() -> {
            TenantContext.setUserId(race.fixture().userId());
            TenantContext.setWorkspaceId(race.fixture().workspaceId());
            try {
                return transaction.execute(status -> {
                    queueService.withdraw(race.fixture().sessionId(), race.fixture().userId(),
                            race.fixture().workspaceId(), race.itemId());
                    withdrawHeld.countDown();
                    awaitLatch(releaseWithdraw, "withdraw transaction release");
                    return null;
                });
            } finally {
                TenantContext.clear();
            }
        });
        try {
            assertTrue(withdrawHeld.await(5, TimeUnit.SECONDS));
            Future<FollowUpQueueService.AdmissionResult> admission = executor.submit(() ->
                    queueService.admitHead(race.fixture().sessionId(),
                            context -> childAdmission(race.fixture(), race.childRunId(), context)));
            awaitSessionLockWait();
            releaseWithdraw.countDown();
            holder.get(10, TimeUnit.SECONDS);
            FollowUpQueueService.AdmissionResult result = admission.get(20, TimeUnit.SECONDS);
            assertFalse(result.admitted(), "an item withdrawn before claim must not be admitted");
            var row = followUpItemRepository.findById(race.itemId()).orElseThrow();
            assertEquals("withdrawn", row.getStatus());
            assertNull(row.getChildRunId());
            assertNull(row.getChildMessageId());
            assertTrue(chatRunRepository.findById(race.childRunId()).isEmpty());
            assertTrue(messageRepository.findBySessionIdOrderByCreatedAtAsc(
                    race.fixture().sessionId()).isEmpty());
        } finally {
            releaseWithdraw.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void admissionWinsWhenItHoldsTheSessionLockBeforeWithdraw() throws Exception {
        RaceFixture race = raceFixture("admission-first");
        CountDownLatch admissionHeld = new CountDownLatch(1);
        CountDownLatch releaseAdmission = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        Future<FollowUpQueueService.AdmissionResult> admission = executor.submit(() ->
                queueService.admitHead(race.fixture().sessionId(), context -> {
                    admissionHeld.countDown();
                    awaitLatch(releaseAdmission, "admission transaction release");
                    return childAdmission(race.fixture(), race.childRunId(), context);
                }));
        Future<CpApiException> withdrawal = null;
        try {
            assertTrue(admissionHeld.await(5, TimeUnit.SECONDS));
            withdrawal = executor.submit(() -> {
                TenantContext.setUserId(race.fixture().userId());
                TenantContext.setWorkspaceId(race.fixture().workspaceId());
                try {
                    queueService.withdraw(race.fixture().sessionId(), race.fixture().userId(),
                            race.fixture().workspaceId(), race.itemId());
                    return null;
                } catch (CpApiException conflict) {
                    return conflict;
                } finally {
                    TenantContext.clear();
                }
            });
            awaitSessionLockWait();
            releaseAdmission.countDown();
            FollowUpQueueService.AdmissionResult winner = admission.get(20, TimeUnit.SECONDS);
            CpApiException conflict = withdrawal.get(20, TimeUnit.SECONDS);
            assertTrue(winner.admitted());
            assertNotNull(conflict, "withdraw must not succeed once the item is admitted");
            assertEquals("FOLLOW_UP_ALREADY_ADMITTED", conflict.getCode());
            Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertEquals(SessionFollowUpItem.STATUS_COMPLETED,
                            followUpItemRepository.findById(race.itemId()).orElseThrow().getStatus()));
            var row = followUpItemRepository.findById(race.itemId()).orElseThrow();
            assertEquals(race.childRunId(), row.getChildRunId());
            assertTrue(chatRunRepository.findById(race.childRunId()).isPresent());
            assertEquals(1, messageRepository.findBySessionIdOrderByCreatedAtAsc(
                    race.fixture().sessionId()).size());
        } finally {
            releaseAdmission.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void startupRecoveryPausesAdmittedItemWithMissingChildAndItsTail() {
        Fixture fixture = fixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        withTenant(fixture, () -> {
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "restart-missing-child-1", new FollowUpCreateRequest(
                            "first restart item", List.of(), branchId, null, null, null));
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "restart-missing-child-2", new FollowUpCreateRequest(
                            "second restart item", List.of(), branchId, null, null, null));
        });
        ChatRun parent = chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow();
        parent.setStatus("succeeded");
        chatRunRepository.saveAndFlush(parent);
        var head = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                fixture.sessionId(), "restart-missing-child-1").orElseThrow();
        ChatRun child = chatRunRepository.saveAndFlush(new ChatRun(
                UUID.randomUUID().toString(), fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                "restart-child-" + UUID.randomUUID(), "a".repeat(64),
                "test-provider", "test-model", "none", "running"));
        head.setStatus(SessionFollowUpItem.STATUS_ADMITTED);
        head.setChildRunId(child.getId());
        head.setAdmittedAt(Instant.now());
        followUpItemRepository.saveAndFlush(head);
        chatRunRepository.delete(child);
        chatRunRepository.flush();
        var missing = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                fixture.sessionId(), "restart-missing-child-1").orElseThrow();
        assertEquals(SessionFollowUpItem.STATUS_ADMITTED, missing.getStatus());
        assertNull(missing.getChildRunId());
        List<String> firstRunWakes = recoverAndCaptureWakes();
        List<SessionFollowUpItem> paused = followUpItemRepository
                .findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                        fixture.sessionId(), SessionFollowUpItemRepository.OUTSTANDING_STATUSES);
        assertEquals(2, paused.size());
        assertEquals(SessionFollowUpItem.STATUS_PAUSED, paused.get(0).getStatus());
        assertEquals(SessionFollowUpItem.PAUSE_CHILD_MISSING, paused.get(0).getPauseReason());
        assertNull(paused.get(0).getPauseRunId());
        assertNull(paused.get(0).getChildRunId());
        assertEquals(SessionFollowUpItem.STATUS_PAUSED, paused.get(1).getStatus());
        assertEquals(SessionFollowUpItem.PAUSE_CHILD_MISSING, paused.get(1).getPauseReason());
        assertNull(paused.get(1).getChildRunId());
        assertFalse(firstRunWakes.contains(fixture.sessionId()));
        List<String> secondRunWakes = recoverAndCaptureWakes();
        List<SessionFollowUpItem> afterSecond = followUpItemRepository
                .findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                        fixture.sessionId(), SessionFollowUpItemRepository.OUTSTANDING_STATUSES);
        assertEquals(2, afterSecond.size());
        assertTrue(afterSecond.stream().allMatch(item ->
                SessionFollowUpItem.STATUS_PAUSED.equals(item.getStatus())
                        && SessionFollowUpItem.PAUSE_CHILD_MISSING.equals(item.getPauseReason())));
        assertFalse(secondRunWakes.contains(fixture.sessionId()));
    }

    @Test
    void startupRecoveryPublishesWakeupForQueuedHeadSession() {
        Fixture fixture = fixture();
        activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        withTenant(fixture, () -> queueService.enqueue(fixture.sessionId(), fixture.userId(),
                fixture.workspaceId(), "restart-wakeup-1", new FollowUpCreateRequest(
                        "queued across restart", List.of(), branchId, null, null, null)));
        List<String> woken = recoverAndCaptureWakes();
        assertTrue(woken.contains(fixture.sessionId()),
                "startup recovery must wake a session whose queue head is still queued");
        var row = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                fixture.sessionId(), "restart-wakeup-1").orElseThrow();
        assertEquals(SessionFollowUpItem.STATUS_QUEUED, row.getStatus());
        assertNull(row.getChildRunId());
        assertNull(row.getAdmittedAt());
    }

    @Test
    void foreignUserAndTenantMismatchCannotTouchAnotherSessionQueue() {
        Fixture owner = fixture();
        Fixture intruder = fixture();
        activeRun(owner);
        String branchId = branchPathService.ensureRootBranchId(owner.sessionId());
        withTenant(owner, () -> queueService.enqueue(owner.sessionId(), owner.userId(), owner.workspaceId(),
                "isolation-item", new FollowUpCreateRequest(
                        "owner only", List.of(), branchId, null, null, null)));
        UUID ownedItem = followUpItemRepository.findBySessionIdAndIdempotencyKey(owner.sessionId(), "isolation-item")
                .orElseThrow().getId();
        withTenant(intruder, () -> {
            CpApiException enqueueError = assertThrows(CpApiException.class, () -> queueService.enqueue(
                    owner.sessionId(), intruder.userId(), intruder.workspaceId(), "intruder-enqueue",
                    new FollowUpCreateRequest("intruder", List.of(), branchId, null, null, null)));
            assertEquals("SESSION_NOT_FOUND", enqueueError.getCode());
            CpApiException withdrawError = assertThrows(CpApiException.class, () -> queueService.withdraw(
                    owner.sessionId(), intruder.userId(), intruder.workspaceId(), ownedItem));
            assertEquals("SESSION_NOT_FOUND", withdrawError.getCode());
        });
        TenantContext.setUserId(owner.userId());
        TenantContext.setWorkspaceId(owner.workspaceId());
        try {
            CpApiException mismatchError = assertThrows(CpApiException.class, () -> queueService.enqueue(
                    owner.sessionId(), intruder.userId(), intruder.workspaceId(), "tenant-mismatch",
                    new FollowUpCreateRequest("mismatch", List.of(), branchId, null, null, null)));
            assertEquals("SESSION_NOT_FOUND", mismatchError.getCode());
        } finally {
            TenantContext.clear();
        }
        var ownerRows = followUpItemRepository.findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                owner.sessionId(), SessionFollowUpItemRepository.OUTSTANDING_STATUSES);
        assertEquals(1, ownerRows.size());
        assertEquals(SessionFollowUpItem.STATUS_QUEUED, ownerRows.get(0).getStatus());
        assertTrue(followUpItemRepository.findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                intruder.sessionId(), SessionFollowUpItemRepository.OUTSTANDING_STATUSES).isEmpty());
    }
}
