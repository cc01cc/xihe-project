package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1905: concurrent last-child join regression on real PostgreSQL.
 *
 * <p>Two controlled interleavings must both produce one singleton parent wake. The test listener
 * runs before production wake handling but only parks the after-commit publishing thread; it never
 * takes product locks or changes the Session-then-Run ordering.</p>
 */
@Import(SpawnLifecycleConcurrencyTest.ListenerProbeConfig.class)
class SpawnLifecycleConcurrencyTest extends AbstractIntegrationTest {

    private static final String SPAWN_TOOL = ChatSubmissionService.SPAWN_TOOL_NAME;
    private static final long JOIN_TIMEOUT_SECONDS = 20;

    @Autowired
    private ChatSubmissionService submissionService;

    @Autowired
    private ChatRunTerminalService chatRunTerminalService;

    @Autowired
    private ChatRunRepository chatRunRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private ProviderConnectionRepository providerConnectionRepository;

    @Autowired
    private com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AgentPrincipalRepository agentPrincipalRepository;

    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    private AuthorizationGrantRepository grantRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private McpInvocationRepository mcpInvocationRepository;

    @Autowired
    private TerminalListenerProbe listenerProbe;

    private String userId;
    private String workspaceId;
    private UUID principalId;
    private final List<String> fixtureRunIds = new java.util.ArrayList<>();

    @AfterEach
    void cleanFixtures() {
        listenerProbe.disarm();
        if (workspaceId != null) {
            SpawnTestSupport.clearForWorkspace(mcpInvocationRepository, jdbcTemplate, workspaceId, fixtureRunIds);
            fixtureRunIds.clear();
            deleteWorkspaceSessions();
        }
        if (principalId != null && workspaceId != null
                && workspaceAgentRepository.existsById(new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)))) {
            workspaceAgentRepository.deleteById(new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)));
        }
        if (principalId != null) {
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId));
            agentPrincipalRepository.deleteById(principalId);
        }
        if (workspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, UUID.fromString(workspaceId));
        }
        if (userId != null) {
            userRepository.deleteById(UUID.fromString(userId));
        }
        userId = null;
        workspaceId = null;
        principalId = null;
    }

    private void deleteWorkspaceSessions() {
        try {
            Awaitility.await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100))
                    .until(() -> {
                        try {
                            TestWorkspaceCleanup.deleteWorkspaceData(jdbcTemplate, workspaceId);
                            return true;
                        } catch (org.springframework.dao.PessimisticLockingFailureException e) {
                            return false;
                        }
                    });
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            throw new AssertionError(
                    "workspace session cleanup did not converge under capture/lock contention", e);
        }
    }

    @Test
    void firstChildListenerSeesSecondStillWaitingAndOnlyTheLastListenerWakes() throws Exception {
        ParentWithChildren fixture = createFanOut("interleaving-one");
        listenerProbe.armOne(fixture.firstChildId(), fixture.secondChildId(), fixture.parentRunId());
        try (TerminalListenerProbe.Armed armed = listenerProbe.armed()) {
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                Future<ChatRunTerminalService.TerminalResult> first = executor.submit(
                        () -> terminalize(fixture.firstChildId()));
                assertTrue(listenerProbe.awaitFirstChild(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        "the first child listener must enter the controlled barrier");

                CountDownLatch secondCommitted = new CountDownLatch(1);
                Future<ChatRunTerminalService.TerminalResult> second = executor.submit(() -> {
                    ChatRunTerminalService.TerminalResult result = terminalize(fixture.secondChildId());
                    secondCommitted.countDown();
                    return result;
                });
                assertTrue(listenerProbe.awaitSecondChild(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        "the second child terminal must publish after its commit");
                assertTrue(secondCommitted.await(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        "the second child terminal transaction must commit while the first is parked");
                assertEquals(ChatRunTerminalService.Outcome.COMMITTED,
                        second.get(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS).outcome());
                listenerProbe.releaseFirstChild();
                assertEquals(ChatRunTerminalService.Outcome.COMMITTED,
                        first.get(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS).outcome());
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
            assertSingleWake(fixture, 1);
        }
    }

    @Test
    void bothChildListenersReleasedTogetherCommitExactlyOneParentWake() throws Exception {
        ParentWithChildren fixture = createFanOut("interleaving-two");
        listenerProbe.armBoth(fixture.firstChildId(), fixture.secondChildId(), fixture.parentRunId());
        try (TerminalListenerProbe.Armed armed = listenerProbe.armed()) {
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                Future<ChatRunTerminalService.TerminalResult> first = executor.submit(
                        () -> terminalize(fixture.firstChildId()));
                Future<ChatRunTerminalService.TerminalResult> second = executor.submit(
                        () -> terminalize(fixture.secondChildId()));
                assertTrue(listenerProbe.awaitFirstChild(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        "the first listener must reach the barrier");
                assertTrue(listenerProbe.awaitSecondChild(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        "the second listener must reach the barrier");
                listenerProbe.releaseBothChildren();
                assertEquals(ChatRunTerminalService.Outcome.COMMITTED,
                        first.get(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS).outcome());
                assertEquals(ChatRunTerminalService.Outcome.COMMITTED,
                        second.get(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS).outcome());
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
            assertSingleWake(fixture, 1);
        }
    }

    private void assertSingleWake(ParentWithChildren fixture, int expectedWakes) {
        ChatRun parent = chatRunRepository.findById(UUID.fromString(fixture.parentRunId())).orElseThrow();
        assertEquals("queued", parent.getStatus(),
                "the last child must move the parent to queued only once");
        assertEquals(null, parent.getAwaitingChildRunId(),
                "the single wake must clear the scalar child anchor");
        assertEquals(null, parent.getAwaitingChildToolCallId(),
                "the single wake must clear the scalar tool-call anchor");

        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_child_joins WHERE parent_run_id = ? AND state = 'joined'",
                Integer.class, UUID.fromString(fixture.parentRunId())),
                "both children must be durably joined");
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS UUID) = ? AND status = 'queued'",
                Integer.class, UUID.fromString(fixture.parentSessionId())),
                "the parent session must own exactly one queued run, not a duplicate parent");
        assertEquals(fixture.parentRunId(), jdbcTemplate.queryForObject(
                "SELECT id::text FROM chat_runs WHERE CAST(session_id AS UUID) = ? AND status = 'queued'",
                String.class, UUID.fromString(fixture.parentSessionId())),
                "the queued row must be the original parent run");
        assertEquals(expectedWakes, listenerProbe.parentWakeEvents(),
                "exactly one queued parent wake event may be published");
    }

    private ParentWithChildren createFanOut(String label) {
        ensureWorkspace();
        Session parentSession = newParentSession("Spawn join concurrency " + label);
        ChatBindingTestSupport.bindNewChatConnection(parentSession, providerConnectionRepository,
                apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parentSession);
        bindPrimaryParticipant(parentSession.getId().toString(), principalId.toString());

        String parentRunId = saveRun(parentSession, "running");
        String firstCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository, parentSession.getId().toString(),
                parentRunId, workspaceId, userId, firstCallId, SPAWN_TOOL, "{\"prompt\":\"join child one\"}");
        ChatSubmissionService.SpawnResult first = spawnDirect(parentRunId, firstCallId);

        String secondCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository, parentSession.getId().toString(),
                parentRunId, workspaceId, userId, secondCallId, SPAWN_TOOL, "{\"prompt\":\"join child two\"}");
        ChatSubmissionService.SpawnInvocation secondInvocation =
                submissionService.prepareSpawnInvocation(parentRunId, secondCallId);
        ChatSubmissionService.SpawnResult second = submissionService.createSpawnFromParent(
                parentRunId, secondCallId, new ChatSubmissionService.SpawnAuthorization(
                        secondInvocation.authorizationBody(), null, null));
        fixtureRunIds.add(second.runId());

        ChatRun parentAfterSpawn = chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow();
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, parentAfterSpawn.getStatus(),
                "the fan-out must leave the parent suspended");

        return new ParentWithChildren(parentSession.getId().toString(), parentRunId,
                first.runId(), second.runId());
    }

    private ChatRunTerminalService.TerminalResult terminalize(String childRunId) {
        return chatRunTerminalService.terminalize(new ChatRunTerminalService.TerminalRequest(
                childRunId, List.of("accepted"), "succeeded", "success", null, null, 0, 0,
                ChatRunTerminalService.TerminalSource.STREAM, null));
    }

    private Session newParentSession(String title) {
        Session session = new Session(workspaceId, userId, title);
        session.setId(UUID.randomUUID());
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.putObject("values");
        session.setConfigSnapshot(snapshot);
        return session;
    }

    private ChatSubmissionService.SpawnResult spawnDirect(String parentRunId, String toolCallId) {
        ChatSubmissionService.SpawnInvocation invocation =
                submissionService.prepareSpawnInvocation(parentRunId, toolCallId);
        ChatSubmissionService.SpawnResult created = submissionService.createSpawnFromParent(
                parentRunId, toolCallId,
                new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(), null, null));
        fixtureRunIds.add(created.runId());
        return created;
    }

    private String saveRun(Session session, String status) {
        String runId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(new ChatRun(
                runId, session.getId().toString(), userId, workspaceId,
                "spawn-join-concurrency-" + runId, "spawn-join-concurrency-hash-" + runId,
                "provider", "model", "workspace", status));
        jdbcTemplate.update("UPDATE chat_runs SET agent_principal_id = CAST(? AS UUID) WHERE id = CAST(? AS UUID)",
                principalId.toString(), runId);
        fixtureRunIds.add(runId);
        return runId;
    }

    private void ensureWorkspace() {
        if (userId != null) {
            return;
        }
        User user = userRepository.save(new User("spawn-join-concurrency-" + UUID.randomUUID() + "@test.com",
                "hash", "Spawn join concurrency test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Spawn join concurrency", userId);
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Spawn join concurrency principal");
        principal.setCreatedByUserId(userId);
        principal.setAgentOwnerUserId(UUID.fromString(userId));
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);
        principalId = principal.getId();
        workspaceAgentRepository.saveAndFlush(
                new WorkspaceAgent(principalId.toString(), workspaceId, capNode()));
    }

    private ArrayNode capNode() {
        ArrayNode cap = objectMapper.createArrayNode();
        ObjectNode atom = objectMapper.createObjectNode();
        atom.put("actionClass", "read");
        cap.add(atom);
        return cap;
    }

    private record ParentWithChildren(String parentSessionId, String parentRunId, String firstChildId,
                                      String secondChildId) {
    }

    @TestConfiguration
    static class ListenerProbeConfig {
        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        TerminalListenerProbe terminalListenerProbe() {
            return new TerminalListenerProbe();
        }
    }

    @Order(Ordered.HIGHEST_PRECEDENCE)
    static final class TerminalListenerProbe {
        private final CountDownLatch firstListenerEntered = new CountDownLatch(1);
        private final CountDownLatch secondListenerEntered = new CountDownLatch(1);
        private final CountDownLatch firstRelease = new CountDownLatch(1);
        private final CountDownLatch secondRelease = new CountDownLatch(1);
        private final AtomicInteger parentWakeEvents = new AtomicInteger();
        private final AtomicInteger enteredChildEvents = new AtomicInteger();

        private volatile boolean armed;
        private volatile String firstChildId;
        private volatile String secondChildId;
        private volatile String parentRunId;
        private volatile boolean blockSecond;

        void armOne(String firstChild, String secondChild, String parent) {
            resetState(firstChild, secondChild, parent, false);
        }

        void armBoth(String firstChild, String secondChild, String parent) {
            resetState(firstChild, secondChild, parent, true);
        }

        Armed armed() {
            return new Armed(this);
        }

        void disarm() {
            armed = false;
            firstRelease.countDown();
            secondRelease.countDown();
        }

        void releaseFirstChild() {
            firstRelease.countDown();
        }

        void releaseBothChildren() {
            firstRelease.countDown();
            secondRelease.countDown();
        }

        boolean awaitFirstChild(long timeout, TimeUnit unit) throws InterruptedException {
            return firstListenerEntered.await(timeout, unit);
        }

        boolean awaitSecondChild(long timeout, TimeUnit unit) throws InterruptedException {
            return secondListenerEntered.await(timeout, unit);
        }

        int parentWakeEvents() {
            return parentWakeEvents.get();
        }

        private synchronized void resetState(String firstChild, String secondChild, String parent,
                                             boolean blockSecondChild) {
            firstChildId = firstChild;
            secondChildId = secondChild;
            parentRunId = parent;
            blockSecond = blockSecondChild;
            parentWakeEvents.set(0);
            enteredChildEvents.set(0);
            armed = true;
            firstRelease.countDown();
        }

        @EventListener
        public void onApplicationEvent(ChatRunTerminalizedEvent event) {
            if (!armed) {
                return;
            }
            if ("queued".equals(event.status()) && event.runId().equals(parentRunId)) {
                parentWakeEvents.incrementAndGet();
                return;
            }
            int childEvent = enteredChildEvents.incrementAndGet();
            if (event.runId().equals(firstChildId)) {
                firstListenerEntered.countDown();
                await(firstRelease);
            } else if (event.runId().equals(secondChildId)) {
                secondListenerEntered.countDown();
                if (blockSecond) {
                    await(secondRelease);
                }
            }
            if (childEvent > 2) {
                throw new IllegalStateException("unexpected extra terminal listener call");
            }
        }

        private static void await(CountDownLatch latch) {
            try {
                if (!latch.await(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("listener barrier timed out");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("listener barrier interrupted", interrupted);
            }
        }

        static final class Armed implements AutoCloseable {
            private final TerminalListenerProbe probe;

            private Armed(TerminalListenerProbe probe) {
                this.probe = probe;
            }

            @Override
            public void close() {
                probe.disarm();
            }
        }
    }
}
