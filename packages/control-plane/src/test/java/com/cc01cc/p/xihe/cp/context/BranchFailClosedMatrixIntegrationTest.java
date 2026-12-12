package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionBranch;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionBranchRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.support.RunLeaseFixture;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BranchFailClosedMatrixIntegrationTest extends AbstractReusableIntegrationTest {
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private BranchPathService branchPathService;
    @Autowired
    private SessionRepository sessionRepository;
    @Autowired
    private SessionBranchRepository sessionBranchRepository;
    @Autowired
    private MessageRepository messageRepository;
    @Autowired
    private ChatRunRepository chatRunRepository;
    @Autowired
    private EventStoreService eventStoreService;
    @Autowired
    private ContextService contextService;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private WorkspaceRepository workspaceRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ObjectMapper objectMapper;
    @PersistenceContext
    private EntityManager entityManager;
    @Autowired
    private AgentRunTokenService runTokens;
    private String userId;
    private String workspaceId;
    @BeforeEach
    void setUpUser() {
        String email = "branch-fc-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        RegisterRequest register = new RegisterRequest(email, TestDataFactory.PASSWORD, "BranchFcTest");
        ResponseEntity<AuthResponse> regResponse = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register", register, AuthResponse.class);
        assertTrue(regResponse.getStatusCode().is2xxSuccessful(),
                "registration must succeed, got " + regResponse.getStatusCode());
        User user = userRepository.findByEmail(email).orElseThrow();
        userId = user.getId().toString();
        workspaceId = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId)).getId().toString();
    }
    @Test
    void snapshotSelectorMatrixFailsClosedWithoutSideEffects() throws Exception {
        Fixture fx = newFixture("fc-snapshot");
        ChatRun leaseRun = ensureLeaseRun(fx.sessionId);
        String lease = RunLeaseFixture.issue(runTokens, leaseRun);
        long eventsBefore = eventCount(fx.sessionId);
        long projectionsBefore = projectionCount(fx.sessionId);
        assertProblem(getSnapshot(fx.sessionId, "?branchId=" + UUID.randomUUID(), lease),
                HttpStatus.NOT_FOUND, "BRANCH_NOT_FOUND");
        assertProblem(getSnapshot(fx.sessionId, "?branchId=not-a-uuid", lease),
                HttpStatus.NOT_FOUND, "BRANCH_NOT_FOUND");
        assertProblem(getSnapshot(fx.sessionId, "?branchId=" + fx.otherRootBranchId, lease),
                HttpStatus.NOT_FOUND, "BRANCH_CROSS_SESSION");
        JsonNode unknownRun = assertProblem(
                getSnapshot(fx.sessionId, "?runId=" + UUID.randomUUID(), lease),
                HttpStatus.FORBIDDEN, "RUN_LEASE_SCOPE_DENIED");
        JsonNode foreignRun = assertProblem(
                getSnapshot(fx.sessionId, "?runId=" + fx.otherRunId, lease),
                HttpStatus.FORBIDDEN, "RUN_LEASE_SCOPE_DENIED");
        assertEquals(code(unknownRun), code(foreignRun),
                "an unknown Run and another Session's Run must be indistinguishable");
        assertProblem(getSnapshot(fx.sessionId,
                        "?branchId=" + fx.branchA + "&runId=" + leaseRun.getId(), lease),
                HttpStatus.CONFLICT, "BRANCH_RUN_MISMATCH");
        ResponseEntity<String> unknownSession = getSnapshot(
                UUID.randomUUID().toString(), "?branchId=" + UUID.randomUUID(), lease);
        assertEquals(HttpStatus.FORBIDDEN, unknownSession.getStatusCode());
        assertEquals("RUN_LEASE_SCOPE_DENIED",
                code(objectMapper.readTree(unknownSession.getBody())));
        assertEquals(eventsBefore, eventCount(fx.sessionId),
                "rejected snapshot selectors must not append Event rows");
        assertEquals(projectionsBefore, projectionCount(fx.sessionId),
                "rejected snapshot selectors must not create projection rows");
        assertEquals(2, countRootsAndChildren(fx.sessionId),
                "rejected snapshot selectors must not create branch rows");
    }
    @Test
    void internalAppendInjectionAndCorrelationMatrixFailsClosed() throws Exception {
        Fixture fx = newFixture("fc-append");
        String lease = leaseFor(fx.sessionId);
        long eventsBefore = eventCount(fx.sessionId);
        long otherEventsBefore = eventCount(fx.otherSessionId);
        Map<String, Object> branchOverride = new HashMap<>();
        branchOverride.put("type", "prompt.admitted");
        branchOverride.put("payload", Map.of("message", Map.of("role", "human", "content", "x")));
        branchOverride.put("branch_id", UUID.randomUUID().toString());
        assertProblem(postEvent(fx.sessionId, branchOverride, lease),
                HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        Map<String, Object> identityOverride = new HashMap<>();
        identityOverride.put("type", "context.env_updated");
        identityOverride.put("payload", Map.of("branch", "main", "head", "h", "is_repository", true));
        identityOverride.put("session_id", fx.otherSessionId);
        identityOverride.put("workspace_id", UUID.randomUUID().toString());
        ResponseEntity<String> injected = postEvent(fx.sessionId, identityOverride, lease);
        assertEquals(HttpStatus.OK, injected.getStatusCode(),
                "un-read identity fields must not turn a valid append into an error");
        assertEquals(eventsBefore + 1, eventCount(fx.sessionId),
                "exactly the valid append may write a row");
        assertEquals(otherEventsBefore, eventCount(fx.otherSessionId),
                "the injected session_id must never receive the event");
        List<String> workspaces = jdbcTemplate.queryForList(
                "select distinct workspace_id::text from context_events where session_id = ?::uuid",
                String.class, fx.sessionId);
        assertEquals(List.of(workspaceId), workspaces,
                "the event must carry the addressed Session's Workspace, not the injected one");
        Map<String, Object> unknownCorrelation = new HashMap<>();
        unknownCorrelation.put("type", "assistant.responded");
        unknownCorrelation.put("payload", Map.of("message", Map.of("role", "ai", "content", "x")));
        unknownCorrelation.put("correlation_id", UUID.randomUUID().toString());
        assertProblem(postEvent(fx.sessionId, unknownCorrelation, lease),
                HttpStatus.NOT_FOUND, "RUN_NOT_FOUND");
        Map<String, Object> foreignCorrelation = new HashMap<>();
        foreignCorrelation.put("type", "assistant.responded");
        foreignCorrelation.put("payload", Map.of("message", Map.of("role", "ai", "content", "x")));
        foreignCorrelation.put("correlation_id", fx.otherRunId);
        assertProblem(postEvent(fx.sessionId, foreignCorrelation, lease),
                HttpStatus.NOT_FOUND, "RUN_NOT_FOUND");
        Map<String, Object> good = new HashMap<>();
        good.put("type", "prompt.admitted");
        good.put("payload", Map.of("message", Map.of("role", "human", "content", "batch-ok")));
        good.put("correlation_id", fx.rootRunId);
        Map<String, Object> bad = new HashMap<>();
        bad.put("type", "assistant.responded");
        bad.put("payload", Map.of("message", Map.of("role", "ai", "content", "batch-bad")));
        bad.put("correlation_id", UUID.randomUUID().toString());
        HttpHeaders headers = internalHeaders(lease);
        ResponseEntity<String> batch = restClient.exchange(
                url("/internal/v1/context/" + fx.sessionId + "/events/batch"),
                HttpMethod.POST, new HttpEntity<>(List.of(good, bad), headers), String.class);
        assertEquals(HttpStatus.NOT_FOUND, batch.getStatusCode(),
                "one unresolvable correlation must abort the whole batch");
        assertEquals(eventsBefore + 1, eventCount(fx.sessionId),
                "only the single valid non-batch append may exist; the rejected batch writes zero rows");
    }
    @Test
    void unregisteredEventTypeFailsClosedOnSingleAndBatch() throws Exception {
        Fixture fx = newFixture("fc-taxonomy");
        String lease = leaseFor(fx.sessionId);
        long eventsBefore = eventCount(fx.sessionId);
        Map<String, Object> unknown = new HashMap<>();
        unknown.put("type", "legacy.test");
        unknown.put("payload", Map.of("message", Map.of("role", "human", "content", "x")));
        assertProblem(postEvent(fx.sessionId, unknown, lease), HttpStatus.BAD_REQUEST,
                "INVALID_EVENT_TYPE");
        assertEquals(eventsBefore, eventCount(fx.sessionId),
                "the rejected unregistered append must write zero rows");
        Map<String, Object> prefixed = new HashMap<>();
        prefixed.put("type", "taskplan.created");
        prefixed.put("payload", Map.of("steps", java.util.List.of("s1")));
        ResponseEntity<String> accepted = postEvent(fx.sessionId, prefixed, lease);
        assertEquals(HttpStatus.OK, accepted.getStatusCode(),
                "a registered prefix family must still be accepted");
        assertEquals(eventsBefore + 1, eventCount(fx.sessionId),
                "the registered append writes exactly one row");
        Map<String, Object> good = new HashMap<>();
        good.put("type", "prompt.admitted");
        good.put("payload", Map.of("message", Map.of("role", "human", "content", "batch-ok")));
        Map<String, Object> bad = new HashMap<>();
        bad.put("type", "legacy.test");
        bad.put("payload", Map.of("message", Map.of("role", "human", "content", "batch-bad")));
        HttpHeaders headers = internalHeaders(lease);
        ResponseEntity<String> batch = restClient.exchange(
                url("/internal/v1/context/" + fx.sessionId + "/events/batch"),
                HttpMethod.POST, new HttpEntity<>(List.of(good, bad), headers), String.class);
        assertProblem(batch, HttpStatus.BAD_REQUEST, "INVALID_EVENT_TYPE");
        assertEquals(eventsBefore + 1, eventCount(fx.sessionId),
                "one unregistered type aborts the whole batch with zero rows");
    }
    @Test
    void correlationAndExplicitBranchConflictFailsClosed() {
        Fixture fx = newFixture("fc-conflict");
        long eventsBefore = eventCount(fx.sessionId);
        CpApiException appendConflict = assertThrows(CpApiException.class,
                () -> eventStoreService.append(fx.sessionId, workspaceId, userId,
                        "assistant.responded",
                        Map.of("message", Map.of("role", "ai", "content", "x")),
                        fx.runAId, fx.rootBranchId));
        assertEquals("BRANCH_RUN_MISMATCH", appendConflict.getCode());
        assertEquals(HttpStatus.CONFLICT, appendConflict.getStatus());
        CpApiException crossSessionBranch = assertThrows(CpApiException.class,
                () -> eventStoreService.append(fx.sessionId, workspaceId, userId,
                        "prompt.admitted",
                        Map.of("message", Map.of("role", "human", "content", "x")),
                        null, fx.otherRootBranchId));
        assertEquals("BRANCH_CROSS_SESSION", crossSessionBranch.getCode());
        assertEquals(HttpStatus.NOT_FOUND, crossSessionBranch.getStatus());
        CpApiException unknownBranch = assertThrows(CpApiException.class,
                () -> eventStoreService.append(fx.sessionId, workspaceId, userId,
                        "prompt.admitted",
                        Map.of("message", Map.of("role", "human", "content", "x")),
                        null, UUID.randomUUID().toString()));
        assertEquals("BRANCH_NOT_FOUND", unknownBranch.getCode());
        assertEquals(HttpStatus.NOT_FOUND, unknownBranch.getStatus());
        CpApiException compactConflict = assertThrows(CpApiException.class,
                () -> contextService.compact(fx.sessionId, workspaceId, userId, null,
                        "auto", fx.runAId, fx.rootBranchId));
        assertEquals("BRANCH_RUN_MISMATCH", compactConflict.getCode());
        assertEquals(HttpStatus.CONFLICT, compactConflict.getStatus());
        assertEquals(eventsBefore, eventCount(fx.sessionId),
                "every conflicting selector must leave the EventStore untouched");
        assertEquals(0L, jdbcTemplate.queryForObject(
                "select count(*) from context_events where session_id = ?::uuid "
                        + "and event_type in ('compaction.applied','compaction.manual_applied',"
                        + "'context.compaction_ineffective')",
                Long.class, fx.sessionId),
                "a rejected compaction must not write summary or diagnostic rows");
    }
    @Test
    void anchorErrorMatrixFailsClosedWithoutSideEffects() {
        Fixture fx = newFixture("fc-anchor");
        long eventsBefore = eventCount(fx.sessionId);
        long branchesBefore = countRootsAndChildren(fx.sessionId);
        CpApiException unknownSession = assertThrows(CpApiException.class,
                () -> branchPathService.resolveAnchor(
                        UUID.randomUUID().toString(), workspaceId, fx.anchorMessageId));
        CpApiException foreignWorkspace = assertThrows(CpApiException.class,
                () -> branchPathService.resolveAnchor(
                        fx.sessionId, UUID.randomUUID().toString(), fx.anchorMessageId));
        assertEquals("SESSION_NOT_FOUND", unknownSession.getCode());
        assertEquals("SESSION_NOT_FOUND", foreignWorkspace.getCode(),
                "a foreign Workspace must not learn that the Session exists");
        CpApiException unknownMessage = assertThrows(CpApiException.class,
                () -> branchPathService.resolveAnchor(
                        fx.sessionId, workspaceId, UUID.randomUUID().toString()));
        CpApiException foreignMessage = assertThrows(CpApiException.class,
                () -> branchPathService.resolveAnchor(
                        fx.sessionId, workspaceId, fx.otherMessageId));
        assertEquals("BRANCH_ANCHOR_NOT_FOUND", unknownMessage.getCode());
        assertEquals("BRANCH_ANCHOR_NOT_FOUND", foreignMessage.getCode(),
                "another Session's message must be indistinguishable from an unknown id");
        ChatRun systemRun = newChatRun(fx.sessionId, fx.rootBranchId, "succeeded");
        Message systemMessage = newMessage(fx.sessionId, MessageRole.SYSTEM,
                systemRun.getId().toString());
        CpApiException roleFailure = assertThrows(CpApiException.class,
                () -> branchPathService.resolveAnchor(
                        fx.sessionId, workspaceId, systemMessage.getId().toString()));
        assertEquals("BRANCH_ANCHOR_ROLE_UNSUPPORTED", roleFailure.getCode());
        assertEquals(HttpStatus.CONFLICT, roleFailure.getStatus());
        Message runless = newMessage(fx.sessionId, MessageRole.USER, null);
        CpApiException runlessFailure = assertThrows(CpApiException.class,
                () -> branchPathService.resolveAnchor(
                        fx.sessionId, workspaceId, runless.getId().toString()));
        assertEquals("BRANCH_ANCHOR_UNAVAILABLE", runlessFailure.getCode());
        ChatRun activeRun = newChatRun(fx.sessionId, fx.rootBranchId, "running");
        Message activeMessage = newMessage(fx.sessionId, MessageRole.USER,
                activeRun.getId().toString());
        CpApiException activeFailure = assertThrows(CpApiException.class,
                () -> branchPathService.resolveAnchor(
                        fx.sessionId, workspaceId, activeMessage.getId().toString()));
        assertEquals("BRANCH_ANCHOR_RUN_ACTIVE", activeFailure.getCode());
        assertEquals(HttpStatus.CONFLICT, activeFailure.getStatus());
        ChatRun uncorrelatedRun = newChatRun(fx.sessionId, fx.rootBranchId, "succeeded");
        Message uncorrelatedMessage = newMessage(fx.sessionId, MessageRole.USER,
                uncorrelatedRun.getId().toString());
        eventStoreService.append(fx.sessionId, workspaceId, userId, "prompt.admitted",
                Map.of("message", Map.of("role", "human", "content", "legacy")));
        CpApiException uncorrelatedFailure = assertThrows(CpApiException.class,
                () -> branchPathService.resolveAnchor(
                        fx.sessionId, workspaceId, uncorrelatedMessage.getId().toString()));
        assertEquals("BRANCH_ANCHOR_UNAVAILABLE", uncorrelatedFailure.getCode());
        assertEquals(eventsBefore + 1, eventCount(fx.sessionId),
                "only the deliberately written legacy row may exist; failed anchors write nothing");
        assertEquals(branchesBefore, countRootsAndChildren(fx.sessionId),
                "failed anchor resolution must not create branch rows");
    }
    @Test
    void crossSessionForkPointIsRejectedByCompositeForeignKey() {
        Fixture fx = newFixture("fc-forkpoint");
        long branchesBefore = countRootsAndChildren(fx.sessionId);
        SessionBranch crossSessionForkPoint = new SessionBranch(UUID.randomUUID(), fx.sessionId);
        crossSessionForkPoint.setParentBranchId(fx.rootBranchId);
        crossSessionForkPoint.setForkPointMessageId(fx.otherMessageId);
        crossSessionForkPoint.setForkPointRunId(fx.otherRunId);
        crossSessionForkPoint.setForkPointSequence(1L);
        crossSessionForkPoint.setIdempotencyKey("fc-cross-session");
        crossSessionForkPoint.setRequestHash("hash-fc-cross-session");
        assertThrows(DataIntegrityViolationException.class,
                () -> sessionBranchRepository.saveAndFlush(crossSessionForkPoint),
                "the (session, message, run) composite FK must reject a foreign fork point");
        assertEquals(branchesBefore, countRootsAndChildren(fx.sessionId),
                "the rejected fork point must not leave a branch row");
    }
    @Test
    void injectedMidTransactionFailureLeavesZeroRowsBehind() {
        Fixture fx = newFixture("fc-rollback");
        long branchesTotalBefore = countAllRows("session_branches");
        long messagesTotalBefore = countAllRows("messages");
        long runsTotalBefore = countAllRows("chat_runs");
        long fixtureBranchesBefore = countRootsAndChildren(fx.sessionId);
        long fixtureMessagesBefore = countSessionRows("messages", fx.sessionId);
        long fixtureRunsBefore = countSessionRows("chat_runs", fx.sessionId);
        UUID doomedSessionId = UUID.randomUUID();
        String marker = "rollback-" + UUID.randomUUID();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        RuntimeException injected = assertThrows(RuntimeException.class, () ->
                transaction.executeWithoutResult(status -> {
                    Session doomed = new Session(workspaceId, userId, "fc-rollback-doomed");
                    doomed.setId(doomedSessionId);
                    sessionRepository.saveAndFlush(doomed);
                    assertNotNull(rootBranchId(doomedSessionId.toString()),
                            "the Session must bootstrap its root Branch in this transaction");
                    Message message = new Message(fx.sessionId, MessageRole.USER, marker);
                    message.setBranchId(fx.rootBranchId);
                    messageRepository.saveAndFlush(message);
                    ChatRun run = new ChatRun(UUID.randomUUID().toString(), fx.sessionId, userId,
                            workspaceId, "fc-rollback-" + UUID.randomUUID(), "a".repeat(64),
                            "test-provider", "test-model", "none", "running");
                    run.setBranchId(fx.rootBranchId);
                    chatRunRepository.saveAndFlush(run);
                    assertEquals(fixtureMessagesBefore + 1,
                            countSessionRows("messages", fx.sessionId),
                            "the Message INSERT must have landed before the failure");
                    assertEquals(fixtureRunsBefore + 1,
                            countSessionRows("chat_runs", fx.sessionId),
                            "the ChatRun INSERT must have landed before the failure");
                    assertEquals(branchesTotalBefore + 1, countAllRows("session_branches"),
                            "the doomed Session's root Branch must have landed before the failure");
                    throw new RuntimeException("V3 deliberate mid-transaction failure");
                }));
        assertEquals("V3 deliberate mid-transaction failure", injected.getMessage(),
                "the failure must propagate to the caller; a swallowed exception would fake a pass");
        assertEquals(branchesTotalBefore, countAllRows("session_branches"),
                "a rolled back write path must leave no session_branches row behind");
        assertEquals(messagesTotalBefore, countAllRows("messages"),
                "a rolled back write path must leave no messages row behind");
        assertEquals(runsTotalBefore, countAllRows("chat_runs"),
                "a rolled back write path must leave no chat_runs row behind");
        assertEquals(fixtureBranchesBefore, countRootsAndChildren(fx.sessionId),
                "the addressed Session must keep exactly its pre-transaction branches");
        assertEquals(fixtureMessagesBefore, countSessionRows("messages", fx.sessionId),
                "the addressed Session must keep exactly its pre-transaction messages");
        assertEquals(fixtureRunsBefore, countSessionRows("chat_runs", fx.sessionId),
                "the addressed Session must keep exactly its pre-transaction runs");
        assertEquals(0L, countSessionRows("sessions", doomedSessionId.toString(), "id"),
                "the doomed Session row itself must be rolled back");
        assertEquals(0L, countRootsAndChildren(doomedSessionId.toString()),
                "the doomed Session must not leave an orphan root branch");
        assertEquals(0L, countSessionRows("messages", doomedSessionId.toString()),
                "the doomed Session must not leave an orphan message");
        assertEquals(0L, countSessionRows("chat_runs", doomedSessionId.toString()),
                "the doomed Session must not leave an orphan run");
    }
    @Test
    void runBranchIdIsImmutableAfterCreationWhileOtherColumnsStillUpdate() {
        Fixture fx = newFixture("fc-immutable");
        assertEquals(0L, anchorReferenceCount(fx.runAId),
                "the probe run must NOT be a fork anchor, otherwise "
                        + "fk_session_branches_anchor_run would mask the ORM-level gap");
        assertEquals(fx.branchA, branchIdInDb(fx.runAId),
                "precondition: the probe run starts bound to its own branch");
        String rewrittenAssistantMessageId = UUID.randomUUID().toString();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.executeWithoutResult(status -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(fx.runAId)).orElseThrow();
            String originalBranchId = run.getBranchId();
            assertEquals(fx.branchA, originalBranchId, "precondition on the managed entity");
            run.setBranchId(fx.rootBranchId);
            run.setAssistantMessageId(rewrittenAssistantMessageId);
            chatRunRepository.saveAndFlush(run);
            entityManager.clear();
            ChatRun reloaded = chatRunRepository.findById(UUID.fromString(fx.runAId)).orElseThrow();
            assertEquals(originalBranchId, reloaded.getBranchId(),
                    "updatable=false must keep the persisted branch_id despite a flushed rewrite");
            assertEquals(rewrittenAssistantMessageId, reloaded.getAssistantMessageId(),
                    "an updatable column must still persist in the same UPDATE, otherwise "
                            + "the branch assertion above would be vacuously green");
        });
        assertEquals(fx.branchA, branchIdInDb(fx.runAId),
                "the chat_runs row itself must still carry the original branch_id");
        assertEquals(rewrittenAssistantMessageId, assistantMessageIdInDb(fx.runAId),
                "the sibling rewrite must be committed, proving the UPDATE really ran");
    }
    private final class Fixture {
        final String sessionId;
        final String rootBranchId;
        final String rootRunId;
        final String runAId;
        final String branchA;
        final String anchorMessageId;
        final String otherSessionId;
        final String otherRootBranchId;
        final String otherRunId;
        final String otherMessageId;
        Fixture(String sessionId, String rootBranchId, String rootRunId, String runAId,
                String branchA, String anchorMessageId, String otherSessionId,
                String otherRootBranchId, String otherRunId, String otherMessageId) {
            this.sessionId = sessionId;
            this.rootBranchId = rootBranchId;
            this.rootRunId = rootRunId;
            this.runAId = runAId;
            this.branchA = branchA;
            this.anchorMessageId = anchorMessageId;
            this.otherSessionId = otherSessionId;
            this.otherRootBranchId = otherRootBranchId;
            this.otherRunId = otherRunId;
            this.otherMessageId = otherMessageId;
        }
    }
    private Fixture newFixture(String title) {
        String sessionId = newSession(title);
        String rootId = rootBranchId(sessionId);
        ChatRun rootRun = newChatRun(sessionId, rootId, "succeeded");
        Message anchorMessage = newMessage(sessionId, MessageRole.USER, rootRun.getId().toString());
        long cursor = eventStoreService.append(sessionId, workspaceId, userId, "prompt.admitted",
                Map.of("message", Map.of("role", "human", "content", "anchor")),
                rootRun.getId().toString()).getSequence();
        SessionBranch branch = new SessionBranch(UUID.randomUUID(), sessionId);
        branch.setParentBranchId(rootId);
        branch.setForkPointMessageId(anchorMessage.getId().toString());
        branch.setForkPointRunId(rootRun.getId().toString());
        branch.setForkPointSequence(cursor);
        branch.setIdempotencyKey("fc-" + title);
        branch.setRequestHash("hash-fc-" + title);
        String branchA = sessionBranchRepository.save(branch).getId().toString();
        String runAId = newChatRun(sessionId, branchA, "succeeded").getId().toString();
        String otherSessionId = newSession(title + "-other");
        String otherRootId = rootBranchId(otherSessionId);
        ChatRun otherRun = newChatRun(otherSessionId, otherRootId, "succeeded");
        Message otherMessage = newMessage(otherSessionId, MessageRole.USER,
                otherRun.getId().toString());
        return new Fixture(sessionId, rootId, rootRun.getId().toString(), runAId, branchA,
                anchorMessage.getId().toString(), otherSessionId, otherRootId,
                otherRun.getId().toString(), otherMessage.getId().toString());
    }
    private ChatRun ensureLeaseRun(String sessionId) {
        return RunLeaseFixture.ensureRun(chatRunRepository, sessionRepository,
                sessionParticipantService, sessionId, userId, workspaceId);
    }
    private String leaseFor(String sessionId) {
        return RunLeaseFixture.issue(runTokens, ensureLeaseRun(sessionId));
    }
    private HttpHeaders internalHeaders(String lease) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAll(RunLeaseFixture.headers(lease));
        return headers;
    }
    private ResponseEntity<String> getSnapshot(String sessionId, String query, String lease) {
        return restClient.exchange(
                url("/internal/v1/context/" + sessionId + "/snapshot" + query),
                HttpMethod.GET, new HttpEntity<>(internalHeaders(lease)), String.class);
    }
    private ResponseEntity<String> postEvent(String sessionId, Map<String, Object> body,
                                             String lease) {
        return restClient.exchange(
                url("/internal/v1/context/" + sessionId + "/events"),
                HttpMethod.POST, new HttpEntity<>(body, internalHeaders(lease)), String.class);
    }
    private JsonNode assertProblem(ResponseEntity<String> response,
                                   HttpStatus expectedStatus, String expectedCode) throws Exception {
        assertEquals(expectedStatus, response.getStatusCode(),
                "expected " + expectedStatus + " for the fail-closed face");
        JsonNode body = objectMapper.readTree(response.getBody());
        assertEquals(expectedCode, code(body),
                "the Problem Details code must be the frozen domain code");
        return body;
    }
    private static String code(JsonNode problem) {
        return problem.path("code").asText("");
    }
    private String newSession(String title) {
        Session session = new Session(workspaceId, userId, title);
        session.setId(UUID.randomUUID());
        return sessionRepository.save(session).getId().toString();
    }
    private String rootBranchId(String sessionId) {
        String rootId = sessionBranchRepository.findBySessionIdAndParentBranchIdIsNull(sessionId)
                .map(branch -> branch.getId().toString())
                .orElse(null);
        assertNotNull(rootId, "every Session must expose exactly one root branch");
        return rootId;
    }
    private ChatRun newChatRun(String sessionId, String branchId, String status) {
        ChatRun run = new ChatRun(UUID.randomUUID().toString(), sessionId, userId, workspaceId,
                "branch-fc-" + UUID.randomUUID(), "a".repeat(64), "test-provider", "test-model",
                "none", status);
        run.setBranchId(branchId);
        return chatRunRepository.save(run);
    }
    private Message newMessage(String sessionId, MessageRole role, String runId) {
        Message message = new Message(sessionId, role, "content-" + UUID.randomUUID());
        message.setRunId(runId);
        return messageRepository.save(message);
    }
    private long eventCount(String sessionId) {
        Long count = jdbcTemplate.queryForObject(
                "select count(*) from context_events where session_id = ?::uuid",
                Long.class, sessionId);
        return count == null ? 0L : count;
    }
    private long projectionCount(String sessionId) {
        Long count = jdbcTemplate.queryForObject(
                "select count(*) from context_projections where session_id = ?::uuid",
                Long.class, sessionId);
        return count == null ? 0L : count;
    }
    private long countRootsAndChildren(String sessionId) {
        Long count = jdbcTemplate.queryForObject(
                "select count(*) from session_branches where session_id = ?::uuid",
                Long.class, sessionId);
        return count == null ? 0L : count;
    }
    private long countAllRows(String table) {
        Long count = jdbcTemplate.queryForObject("select count(*) from " + table, Long.class);
        return count == null ? 0L : count;
    }
    private long countSessionRows(String table, String sessionId) {
        return countSessionRows(table, sessionId, "session_id");
    }
    private long countSessionRows(String table, String id, String column) {
        Long count = jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + column + " = ?::uuid",
                Long.class, id);
        return count == null ? 0L : count;
    }
    private long anchorReferenceCount(String runId) {
        Long count = jdbcTemplate.queryForObject(
                "select count(*) from session_branches where fork_point_run_id = ?::uuid",
                Long.class, runId);
        return count == null ? 0L : count;
    }
    private String branchIdInDb(String runId) {
        return jdbcTemplate.queryForObject(
                "select branch_id::text from chat_runs where id = ?::uuid", String.class, runId);
    }
    private String assistantMessageIdInDb(String runId) {
        return jdbcTemplate.queryForObject(
                "select assistant_message_id::text from chat_runs where id = ?::uuid",
                String.class, runId);
    }
}
