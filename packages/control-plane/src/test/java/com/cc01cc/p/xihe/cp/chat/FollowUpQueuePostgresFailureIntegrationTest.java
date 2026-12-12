package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionFollowUpItem;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentTestData;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FollowUpQueuePostgresFailureIntegrationTest extends FollowUpQueuePostgresIntegrationTestBase {
    @Test
    void sessionDeleteIntentRejectsQueueAndNormalChatMutations() {
        Fixture fixture = boundFixture();
        activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        withTenant(fixture, () -> queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                "deleting-item", new FollowUpCreateRequest(
                        "queued before delete intent", List.of(), branchId, null, null, null)));
        UUID itemId = followUpItemRepository.findBySessionIdAndIdempotencyKey(fixture.sessionId(), "deleting-item")
                .orElseThrow().getId();
        Session session = sessionRepository.findById(UUID.fromString(fixture.sessionId())).orElseThrow();
        session.setDeleteRequestedAt(Instant.now());
        sessionRepository.saveAndFlush(session);
        withTenant(fixture, () -> {
            CpApiException enqueueError = assertThrows(CpApiException.class, () -> queueService.enqueue(
                    fixture.sessionId(), fixture.userId(), fixture.workspaceId(), "during-delete",
                    new FollowUpCreateRequest("blocked", List.of(), branchId, null, null, null)));
            assertEquals("SESSION_DELETING", enqueueError.getCode());
            CpApiException withdrawError = assertThrows(CpApiException.class, () -> queueService.withdraw(
                    fixture.sessionId(), fixture.userId(), fixture.workspaceId(), itemId));
            assertEquals("SESSION_DELETING", withdrawError.getCode());
        });
        String rejectedRunId = UUID.randomUUID().toString();
        CpApiException chatError = assertThrows(CpApiException.class, () -> chatSubmissionService.create(
                rejectedRunId, fixture.sessionId(), fixture.userId(), fixture.workspaceId(), branchId,
                "deleting-chat-idem", "deleting-chat-hash",
                "test-provider", "test-model", "none", null, null, "deleting-lease",
                UUID.randomUUID().toString(), "blocked message", "[]", List.of()));
        assertEquals("SESSION_DELETING", chatError.getCode());
        assertTrue(chatRunRepository.findById(UUID.fromString(rejectedRunId)).isEmpty());
        assertTrue(messageRepository.findBySessionIdOrderByCreatedAtAsc(fixture.sessionId()).isEmpty());
        var rows = followUpItemRepository.findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                fixture.sessionId(), SessionFollowUpItemRepository.OUTSTANDING_STATUSES);
        assertEquals(1, rows.size());
        assertEquals(SessionFollowUpItem.STATUS_QUEUED, rows.get(0).getStatus());
    }

    @Test
    void fifoAdmitsSingleChildAndAdvancesNextAfterChildSucceeded() throws Exception {
        Fixture fixture = boundFixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        withTenant(fixture, () -> {
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "fifo-first", new FollowUpCreateRequest(
                            "first follow-up", List.of(), branchId, null, null, null));
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "fifo-second", new FollowUpCreateRequest(
                            "second follow-up", List.of(), branchId, null, null, null));
        });
        ChatRun parent = chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow();
        parent.setStatus("failed");
        chatRunRepository.saveAndFlush(parent);
        List<String> woken = new ArrayList<>();
        try (AutoCloseable wakeCapture = captureWakesInto(woken)) {
            UUID childOneId = UUID.randomUUID();
            var first = queueService.admitHead(fixture.sessionId(),
                    context -> childAdmission(fixture, childOneId, context));
            assertTrue(first.admitted());
            assertEquals(childOneId, first.childRunId());
            var admitted = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                    fixture.sessionId(), "fifo-first").orElseThrow();
            assertEquals("first follow-up",
                    messageRepository.findById(admitted.getChildMessageId()).orElseThrow().getContent());
            assertNull(admitted.getContent());
            var blockedAttempt = queueService.admitHead(fixture.sessionId(),
                    context -> childAdmission(fixture, UUID.randomUUID(), context));
            assertFalse(blockedAttempt.admitted());
            assertEquals(2, runsFor(fixture));
            ChatRun childOne = chatRunRepository.findById(childOneId).orElseThrow();
            childOne.setStatus("succeeded");
            childOne.setLeaseOwner(null);
            childOne.setLeaseExpiresAt(null);
            chatRunRepository.saveAndFlush(childOne);
            queueService.settleTerminal(fixture.sessionId(), childOneId.toString(), "succeeded");
            var settled = followUpItemRepository.findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                    fixture.sessionId(), SessionFollowUpItemRepository.OUTSTANDING_STATUSES);
            assertEquals(1, settled.size());
            assertEquals("second follow-up", settled.get(0).getContent());
            Awaitility.await().atMost(Duration.ofSeconds(10))
                    .until(() -> woken.contains(fixture.sessionId()));
            queueService.admitHead(fixture.sessionId(),
                    context -> childAdmission(fixture, UUID.randomUUID(), context));
            Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                var next = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                        fixture.sessionId(), "fifo-second").orElseThrow();
                assertEquals(SessionFollowUpItem.STATUS_COMPLETED, next.getStatus());
                assertNotNull(next.getChildRunId());
                assertNotEquals(childOneId, next.getChildRunId());
            });
            var next = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                    fixture.sessionId(), "fifo-second").orElseThrow();
            assertEquals("second follow-up",
                    messageRepository.findById(next.getChildMessageId()).orElseThrow().getContent());
            assertEquals(3, runsFor(fixture));
            var done = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                    fixture.sessionId(), "fifo-first").orElseThrow();
            assertEquals(SessionFollowUpItem.STATUS_COMPLETED, done.getStatus());
            assertNotNull(done.getCompletedAt());
        }
    }

    @Test
    void capacityCountsQueuedAdmittedAndPausedAndReleasesOnWithdrawAndCompletion() {
        Fixture fixture = boundFixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        for (int i = 1; i <= 5; i++) {
            int sequence = i;
            withTenant(fixture, () -> queueService.enqueue(fixture.sessionId(), fixture.userId(),
                    fixture.workspaceId(), "cap-" + sequence, new FollowUpCreateRequest(
                            "capacity " + sequence, List.of(), branchId, null, null, null)));
        }
        CpApiException fullError = assertThrows(CpApiException.class, () -> withTenant(fixture,
                () -> queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                        "cap-6", new FollowUpCreateRequest(
                                "capacity 6", List.of(), branchId, null, null, null))));
        assertEquals("FOLLOW_UP_QUEUE_FULL", fullError.getCode());
        assertEquals(5, snapshotAs(fixture).outstandingCount());
        assertEquals("queued", snapshotAs(fixture).queueState());
        ChatRun parent = chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow();
        parent.setStatus("failed");
        chatRunRepository.saveAndFlush(parent);
        UUID childOneId = UUID.randomUUID();
        assertTrue(queueService.admitHead(fixture.sessionId(),
                context -> childAdmission(fixture, childOneId, context)).admitted());
        assertEquals(5, snapshotAs(fixture).outstandingCount());
        ChatRun childOne = chatRunRepository.findById(childOneId).orElseThrow();
        childOne.setStatus("succeeded");
        chatRunRepository.saveAndFlush(childOne);
        queueService.settleTerminal(fixture.sessionId(), childOneId.toString(), "succeeded");
        assertEquals(4, snapshotAs(fixture).outstandingCount());
        withTenant(fixture, () -> queueService.enqueue(fixture.sessionId(), fixture.userId(),
                fixture.workspaceId(), "cap-6", new FollowUpCreateRequest(
                        "capacity 6", List.of(), branchId, null, null, null)));
        assertEquals(5, snapshotAs(fixture).outstandingCount());
        CpApiException fullAgain = assertThrows(CpApiException.class, () -> withTenant(fixture,
                () -> queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                        "cap-7", new FollowUpCreateRequest(
                                "capacity 7", List.of(), branchId, null, null, null))));
        assertEquals("FOLLOW_UP_QUEUE_FULL", fullAgain.getCode());
        String pausedRunId = activeRun(fixture);
        ChatRun pausedRun = chatRunRepository.findById(UUID.fromString(pausedRunId)).orElseThrow();
        pausedRun.setStatus("cancelled");
        chatRunRepository.saveAndFlush(pausedRun);
        queueService.settleTerminal(fixture.sessionId(), pausedRunId, "cancelled");
        assertEquals(5, snapshotAs(fixture).outstandingCount());
        assertEquals("paused", snapshotAs(fixture).queueState());
        UUID withdrawable = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                fixture.sessionId(), "cap-3").orElseThrow().getId();
        withTenant(fixture, () -> queueService.withdraw(
                fixture.sessionId(), fixture.userId(), fixture.workspaceId(), withdrawable));
        assertEquals(4, snapshotAs(fixture).outstandingCount());
        withTenant(fixture, () -> queueService.enqueue(fixture.sessionId(), fixture.userId(),
                fixture.workspaceId(), "cap-7", new FollowUpCreateRequest(
                        "capacity 7", List.of(), branchId, null, null, null)));
        assertEquals(5, snapshotAs(fixture).outstandingCount());
    }

    @Test
    void ambiguousChildTerminalizePausesQueueAndContinueOnlyAdvancesTail() throws Exception {
        Fixture fixture = boundFixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        withTenant(fixture, () -> {
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "ambiguous-first", new FollowUpCreateRequest(
                            "first follow-up", List.of(), branchId, null, null, null));
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "ambiguous-second", new FollowUpCreateRequest(
                            "second follow-up", List.of(), branchId, null, null, null));
        });
        ChatRun parent = chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow();
        parent.setStatus("failed");
        chatRunRepository.saveAndFlush(parent);
        List<String> woken = new ArrayList<>();
        try (AutoCloseable wakeCapture = captureWakesInto(woken)) {
            UUID childOneId = UUID.randomUUID();
            assertTrue(queueService.admitHead(fixture.sessionId(),
                    context -> childAdmission(fixture, childOneId, context)).admitted());
            ChatRun childOne = chatRunRepository.findById(childOneId).orElseThrow();
            childOne.setStatus("ambiguous");
            childOne.setLeaseOwner(null);
            childOne.setLeaseExpiresAt(null);
            chatRunRepository.saveAndFlush(childOne);
            queueService.settleTerminal(fixture.sessionId(), childOneId.toString(), "ambiguous");
            assertEquals("ambiguous", chatRunRepository.findById(childOneId).orElseThrow().getStatus());
            var paused = followUpItemRepository.findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                    fixture.sessionId(), SessionFollowUpItemRepository.OUTSTANDING_STATUSES);
            assertEquals(2, paused.size());
            for (SessionFollowUpItem item : paused) {
                assertEquals(SessionFollowUpItem.STATUS_PAUSED, item.getStatus());
                assertEquals(SessionFollowUpItem.PAUSE_CHILD_AMBIGUOUS, item.getPauseReason());
                assertEquals(childOneId, item.getPauseRunId());
            }
            Awaitility.await().atMost(Duration.ofSeconds(10))
                    .until(() -> woken.contains(fixture.sessionId()));
            TenantContext.setUserId(fixture.userId());
            TenantContext.setWorkspaceId(fixture.workspaceId());
            try {
                queueService.continueQueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId());
            } finally {
                TenantContext.clear();
            }
            var consumed = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                    fixture.sessionId(), "ambiguous-first").orElseThrow();
            assertEquals(SessionFollowUpItem.STATUS_COMPLETED, consumed.getStatus());
            assertEquals(childOneId, consumed.getChildRunId());
            queueService.admitHead(fixture.sessionId(),
                    context -> childAdmission(fixture, UUID.randomUUID(), context));
            Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                var tail = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                        fixture.sessionId(), "ambiguous-second").orElseThrow();
                assertEquals(SessionFollowUpItem.STATUS_COMPLETED, tail.getStatus());
                assertNotNull(tail.getChildRunId());
                assertNotEquals(childOneId, tail.getChildRunId());
            });
            assertEquals(3, runsFor(fixture));
            assertEquals("ambiguous", chatRunRepository.findById(childOneId).orElseThrow().getStatus());
            assertEquals(1, messageRepository.findBySessionIdOrderByCreatedAtAsc(fixture.sessionId()).stream()
                    .filter(message -> "first follow-up".equals(message.getContent())).count());
        }
    }

    @Test
    void staleAttachmentOwnershipFailsClosedAndPausesQueue() {
        Fixture fixture = boundFixture();
        User otherOwner = userRepository.saveAndFlush(new User("stale-owner-" + UUID.randomUUID() + "@test.com", "hash", "Stale owner"));
        FileStorageService.ChatAttachment savedFile = ChatAttachmentTestData.textDraft(
                fileStorageService, fileBindingService,
                UUID.fromString(fixture.userId()), UUID.fromString(fixture.workspaceId()),
                UUID.fromString(fixture.sessionId()), "stale.txt");
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        withTenant(fixture, () -> queueService.enqueue(fixture.sessionId(), fixture.userId(),
                fixture.workspaceId(), "stale-attach", new FollowUpCreateRequest(
                        "with attachment", List.of(savedFile.fileId().toString()),
                        branchId, null, null, null)));
        ChatRun parent = chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow();
        parent.setStatus("failed");
        chatRunRepository.saveAndFlush(parent);
        jdbcTemplate.update("UPDATE files SET owner_user_id = ? WHERE id = ?",
                otherOwner.getId(), savedFile.fileId());
        UUID rejectedChildId = UUID.randomUUID();
        var result = queueService.admitHead(fixture.sessionId(),
                context -> childAdmission(fixture, rejectedChildId, context));
        assertFalse(result.admitted());
        assertEquals(SessionFollowUpItem.PAUSE_ATTACHMENT_UNAVAILABLE, result.blockedReason());
        var item = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                fixture.sessionId(), "stale-attach").orElseThrow();
        assertEquals(SessionFollowUpItem.STATUS_PAUSED, item.getStatus());
        assertEquals(SessionFollowUpItem.PAUSE_ATTACHMENT_UNAVAILABLE, item.getPauseReason());
        assertTrue(chatRunRepository.findById(rejectedChildId).isEmpty());
        assertEquals(1, runsFor(fixture));
        assertTrue(messageRepository.findBySessionIdOrderByCreatedAtAsc(fixture.sessionId()).isEmpty());
    }

    @Test
    void sessionDeletionCascadesQueueItemsRunsAndMessages() {
        Fixture fixture = boundFixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        withTenant(fixture, () -> {
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "delete-cascade-1", new FollowUpCreateRequest(
                            "first to delete", List.of(), branchId, null, null, null));
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "delete-cascade-2", new FollowUpCreateRequest(
                            "second to delete", List.of(), branchId, null, null, null));
        });
        assertTrue(runsFor(fixture) > 0);
        Session session = sessionRepository.findById(UUID.fromString(fixture.sessionId())).orElseThrow();
        sessionRepository.delete(session);
        sessionRepository.flush();
        assertTrue(sessionRepository.findById(UUID.fromString(fixture.sessionId())).isEmpty());
        assertTrue(followUpItemRepository.findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                fixture.sessionId(), SessionFollowUpItemRepository.OUTSTANDING_STATUSES).isEmpty());
        assertEquals(0, runsFor(fixture));
        assertTrue(messageRepository.findBySessionIdOrderByCreatedAtAsc(fixture.sessionId()).isEmpty());
    }

    @Test
    @Order(1)
    void preDispatchFailureTerminalizesChildAmbiguouslyAndPausesQueue() {
        Fixture fixture = boundFixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        withTenant(fixture, () -> {
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "failure-first", new FollowUpCreateRequest(
                            "first follow-up", List.of(), branchId, null, null, null));
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "failure-second", new FollowUpCreateRequest(
                            "second follow-up", List.of(), branchId, null, null, null));
        });
        ChatRun parent = chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow();
        parent.setStatus("failed");
        chatRunRepository.saveAndFlush(parent);
        UUID childOneId = UUID.randomUUID();
        assertTrue(queueService.admitHead(fixture.sessionId(),
                context -> childAdmission(fixture, childOneId, context)).admitted());
        ChatRun childOne = chatRunRepository.findById(childOneId).orElseThrow();
        childOne.setStatus("succeeded");
        childOne.setLeaseOwner(null);
        childOne.setLeaseExpiresAt(null);
        chatRunRepository.saveAndFlush(childOne);
        queueService.settleTerminal(fixture.sessionId(), childOneId.toString(), "succeeded");
        UUID childTwoId = UUID.randomUUID();
        var second = queueService.admitHead(fixture.sessionId(), context -> {
            FollowUpQueueService.ChildAdmission admission = childAdmission(fixture, childTwoId, context);
            com.cc01cc.p.xihe.cp.chat.entity.Message childMessage =
                    messageRepository.findById(admission.messageId()).orElseThrow();
            childMessage.setAttachments("not-a-json-array-of-attachment-refs");
            messageRepository.saveAndFlush(childMessage);
            return admission;
        });
        assertTrue(second.admitted());
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun childTwo = chatRunRepository.findById(childTwoId).orElseThrow();
            assertEquals("ambiguous", childTwo.getStatus());
            assertEquals("FOLLOW_UP_DISPATCH_FAILED", childTwo.getErrorCode());
            var failedItem = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                    fixture.sessionId(), "failure-second").orElseThrow();
            assertEquals(SessionFollowUpItem.STATUS_PAUSED, failedItem.getStatus());
            assertEquals(SessionFollowUpItem.PAUSE_CHILD_AMBIGUOUS, failedItem.getPauseReason());
            assertEquals(childTwoId, failedItem.getPauseRunId());
            assertEquals(childTwoId, failedItem.getChildRunId());
        });
        assertEquals(3, runsFor(fixture));
        var consumed = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                fixture.sessionId(), "failure-first").orElseThrow();
        assertEquals(SessionFollowUpItem.STATUS_COMPLETED, consumed.getStatus());
    }

    @Test
    void stalePrincipalBindingAdmitsANullPrincipalChildThatFailsAtDispatch() {
        Fixture fixture = boundFixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        withTenant(fixture, () -> queueService.enqueue(fixture.sessionId(), fixture.userId(),
                fixture.workspaceId(), "stale-principal", new FollowUpCreateRequest(
                        "queued before the binding is revoked", List.of(),
                        branchId, null, null, null)));
        ChatRun parent = chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow();
        parent.setStatus("failed");
        chatRunRepository.saveAndFlush(parent);
        sessionParticipantRepository
                .findBySessionIdOrderByOrderIndexAsc(UUID.fromString(fixture.sessionId()))
                .forEach(sessionParticipantRepository::delete);
        UUID childId = UUID.randomUUID();
        assertTrue(queueService.admitHead(
                fixture.sessionId(), context -> childAdmission(fixture, childId, context)).admitted());
        assertEquals(2, runsFor(fixture));
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun child = chatRunRepository.findById(childId).orElseThrow();
            assertNull(child.getAgentPrincipalId());
            assertEquals("failed", child.getStatus());
            assertEquals("AGENT_PRINCIPAL_MISSING", child.getErrorCode());
            var item = followUpItemRepository.findBySessionIdAndIdempotencyKey(
                    fixture.sessionId(), "stale-principal").orElseThrow();
            assertEquals(SessionFollowUpItem.STATUS_COMPLETED, item.getStatus());
            assertEquals(childId, item.getChildRunId());
        });
        assertEquals(1, messageRepository.findBySessionIdOrderByCreatedAtAsc(fixture.sessionId()).size());
    }

    @Test
    void cancelledParentPausesFifoAndContinueRollbackKeepsItPaused() {
        Fixture fixture = fixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        withTenant(fixture, () -> {
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "cancelled-tail-1", new FollowUpCreateRequest(
                            "first follow-up", List.of(), branchId, null, null, null));
            queueService.enqueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                    "cancelled-tail-2", new FollowUpCreateRequest(
                            "second follow-up", List.of(), branchId, null, null, null));
        });
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.executeWithoutResult(status -> {
            sessionRepository.findByIdForUpdate(UUID.fromString(fixture.sessionId())).orElseThrow();
            ChatRun parent = chatRunRepository.findByIdForUpdate(UUID.fromString(parentRunId)).orElseThrow();
            parent.setStatus("cancelled");
            chatRunRepository.saveAndFlush(parent);
            queueService.settleTerminal(fixture.sessionId(), parentRunId, "cancelled");
        });
        List<com.cc01cc.p.xihe.cp.chat.entity.SessionFollowUpItem> paused = followUpItemRepository
                .findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                        fixture.sessionId(), SessionFollowUpItemRepository.OUTSTANDING_STATUSES);
        assertEquals(2, paused.size());
        assertTrue(paused.stream().allMatch((item) -> "paused".equals(item.getStatus())));
        assertTrue(paused.stream().allMatch((item) -> "parent_cancelled".equals(item.getPauseReason())));
        assertTrue(paused.stream().allMatch((item) -> parentRunId.equals(item.getPauseRunId().toString())));
        withTenant(fixture, () -> assertThrows(RollbackProbe.class,
                () -> transaction.executeWithoutResult(status -> {
                    queueService.continueQueue(fixture.sessionId(), fixture.userId(), fixture.workspaceId());
                    throw new RollbackProbe();
                })));
        List<com.cc01cc.p.xihe.cp.chat.entity.SessionFollowUpItem> afterRollback = followUpItemRepository
                .findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                        fixture.sessionId(), SessionFollowUpItemRepository.OUTSTANDING_STATUSES);
        assertEquals(2, afterRollback.size());
        assertTrue(afterRollback.stream().allMatch((item) -> "paused".equals(item.getStatus())));
    }
}
