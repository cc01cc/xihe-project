package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunHistoryRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import static org.junit.jupiter.api.Assertions.assertTrue;

abstract class TerminalInboxAtomicityIntegrationTestBase extends AbstractIntegrationTest {
    static java.util.concurrent.ThreadFactory namedFactory(final String purpose) {
        final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, purpose + "-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    @Autowired UserRepository userRepository;

    @Autowired WorkspaceRepository workspaceRepository;

    @Autowired WorkspaceFixture workspaceFixture;

    @Autowired AgentPrincipalRepository agentPrincipalRepository;

    @Autowired WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired SessionRepository sessionRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;

    @Autowired ChatRunRepository chatRunRepository;

    @Autowired ChatRunHistoryRepository historyRepository;

    @Autowired com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository mcpInvocationRepository;

    @Autowired ChatRunTerminalService terminalService;

    @Autowired ChatRunTransportService transportAttempts;

    @Autowired SessionService sessionService;

    @Autowired ChatRunCancellationService cancellationService;

    @Autowired ChatRunRecoveryService recoveryService;

    @Autowired ChatActiveRunRegistry activeRunRegistry;

    @Autowired ChatSubmissionService submissionService;

    @Autowired BranchPathService branchPathService;

    @Autowired ObjectMapper objectMapper;

    @Autowired JdbcTemplate jdbcTemplate;

    @Autowired PlatformTransactionManager transactionManager;

    @MockitoSpyBean SseEmitterManager sseEmitterManager;

    String userId;

    String workspaceId;

    UUID principalId;

    JsonNode permissionSnapshot;

    @BeforeEach
    void createTenant() {
        User user = userRepository.save(new User("t26b-" + UUID.randomUUID() + "@test.com",
                "hash", "T2.6b inbox terminal integration"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("T2.6b inbox test", userId);
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("T2.6b principal");
        principal.setCreatedByUserId(userId);
        ObjectNode template = objectMapper.createObjectNode();
        template.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(template);
        principalId = agentPrincipalRepository.saveAndFlush(principal).getId();
        permissionSnapshot = capabilitySnapshot();
        workspaceAgentRepository.saveAndFlush(
                new WorkspaceAgent(principalId.toString(), workspaceId, permissionSnapshot));
    }

    RunFixture createRun(Session session) {
        String runId = UUID.randomUUID().toString();
        String requestId = UUID.randomUUID().toString();
        ChatRun run = new ChatRun(runId, session.getId().toString(), userId, workspaceId,
                requestId, "t26b-hash-" + runId,
                "provider", "model", "workspace", "running");
        run = chatRunRepository.saveAndFlush(run);
        jdbcTemplate.update("UPDATE chat_runs SET agent_principal_id = CAST(? AS UUID) WHERE id = CAST(? AS UUID)", principalId.toString(), runId);
        return new RunFixture(session, run);
    }

    String spawnItem(RunFixture parent) {
        String toolCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository,
                parent.session().getId().toString(), parent.run().getId().toString(), workspaceId, userId,
                toolCallId, "spawn_agent", "{}");
        return toolCallId;
    }

    ChatSubmissionService.Submission createParentRun(String runId, Session session) {
        String branchId = branchPathService.ensureRootBranchId(session.getId().toString());
        return submissionService.create(runId, session.getId().toString(), userId, workspaceId,
                branchId, "claim-idem-" + runId, "a".repeat(64), "provider", "model",
                "workspace", null, null, "t26b-claim", UUID.randomUUID().toString(),
                "process pending child notices", "[]", List.of());
    }

    UUID insertPendingInbox(UUID parentSessionId) {
        UUID inboxId = UUID.randomUUID();
        UUID childSessionId = UUID.randomUUID();
        UUID childRunId = UUID.randomUUID();
        String payload = "{\"sessionId\":\"" + childSessionId + "\",\"runId\":\"" + childRunId
                + "\",\"state\":\"success\"}";
        jdbcTemplate.update("INSERT INTO inbox (id, to_session_id, type, ref, payload_pointer) "
                        + "VALUES (?, ?, 'child_terminal', ?, CAST(? AS jsonb))",
                inboxId, parentSessionId, childRunId, payload);
        return inboxId;
    }

    String claimedRunId(UUID inboxId) {
        return jdbcTemplate.queryForObject("SELECT injected_run_id::text FROM inbox WHERE id = CAST(? AS UUID)",
                String.class, inboxId);
    }

    SpawnFixture attachChild(RunFixture parent, String toolCallId, String title) {
        Session childSession = createSession(title, Session.KIND_SPAWN, parent);
        RunFixture child = createRun(childSession);
        String assistantMessageId = UUID.randomUUID().toString();
        ChatRun updatedChild = chatRunRepository.findById(child.run().getId()).orElseThrow();
        updatedChild.setOrigin(ChatRun.ORIGIN_SPAWN);
        updatedChild.setAssistantMessageId(assistantMessageId);
        updatedChild.setWaitingOnRunId(parent.run().getId().toString());
        updatedChild.setWaitingToolCallId(toolCallId);
        chatRunRepository.saveAndFlush(updatedChild);
        return new SpawnFixture(parent, child, assistantMessageId, toolCallId);
    }

    SpawnFixture createSpawnFixture(boolean createWaitingLink) {
        RunFixture parent = createRun(createSession("parent", null, null));
        SpawnFixture fixture = attachChild(parent, spawnItem(parent), "child");
        if (!createWaitingLink) {
            ChatRun unlinked = chatRunRepository.findById(fixture.child().run().getId()).orElseThrow();
            unlinked.setWaitingOnRunId(null);
            unlinked.setWaitingToolCallId(null);
            chatRunRepository.saveAndFlush(unlinked);
        }
        return fixture;
    }

    Session createSession(String title, String kind, RunFixture parent) {
        Session session = new Session(workspaceId, userId, title);
        session.setId(UUID.randomUUID());
        if (kind != null) {
            session.setKind(kind);
            session.setSpawnedFromSessionId(parent.session().getId());
            session.setSpawnedFromRunId(parent.run().getId());
            session.setSpawnedAt(Instant.now());
        }
        ChatBindingTestSupport.bindNewChatConnection(
                session, providerConnectionRepository, apiRequestTemplates, userId);
        Session saved = sessionRepository.saveAndFlush(session);
        bindPrimaryParticipant(saved.getId().toString(), principalId.toString());
        return saved;
    }

    String spawnAuthorizationBody(String prompt) {
        return SpawnAgents.authorizationBody(
                new SpawnAgents.SpawnArguments(prompt, null), objectMapper);
    }

    ChatRunTerminalService.TerminalRequest request(RunFixture run, String status, String outcome,
                                                           String errorCode,
                                                           ChatRunTerminalService.TerminalSource mode) {
        return requestExpected(run, List.of(run.run().getStatus()), status, outcome, errorCode, mode);
    }

    ChatRunTerminalService.TerminalRequest requestExpected(RunFixture run, List<String> expected,
                                                                   String status, String outcome,
                                                                   String errorCode,
                                                                   ChatRunTerminalService.TerminalSource mode) {
        String detail = errorCode == null ? null : "terminal inbox test error";
        return new ChatRunTerminalService.TerminalRequest(run.run().getId().toString(),
                expected, status, outcome, errorCode, detail,
                run.run().getTokenCount(), run.run().getAssistantChars(), mode, List.of());
    }

    ArrayNode capabilitySnapshot() {
        ArrayNode caps = objectMapper.createArrayNode();
        ObjectNode read = objectMapper.createObjectNode();
        read.put("actionClass", "read");
        caps.add(read);
        return caps;
    }

    int inboxCountForParent(UUID parentSessionId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM inbox WHERE to_session_id = CAST(? AS UUID)",
                Integer.class, parentSessionId.toString());
    }

    int inboxCountForRef(UUID childRunId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM inbox WHERE ref = CAST(? AS UUID)",
                Integer.class, childRunId.toString());
    }

    int totalSessionRows() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM sessions", Integer.class);
    }

    String payloadField(RunFixture fixture, String field) {
        return jdbcTemplate.queryForObject(
                "SELECT payload_pointer->>'" + field + "' FROM inbox WHERE ref = CAST(? AS UUID)",
                String.class, fixture.run().getId().toString());
    }

    Set<String> payloadKeys(RunFixture fixture) {
        List<String> keys = jdbcTemplate.queryForList(
                "SELECT jsonb_object_keys(payload_pointer::jsonb) FROM inbox WHERE ref = CAST(? AS UUID)",
                String.class, fixture.run().getId().toString());
        return new LinkedHashSet<>(keys);
    }

    String injectedRunId(RunFixture fixture) {
        return jdbcTemplate.queryForObject("SELECT injected_run_id::text FROM inbox WHERE ref = CAST(? AS UUID)",
                String.class, fixture.run().getId().toString());
    }

    static <T> T join(Future<T> future) {
        try {
            return future.get(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("barrier future interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("barrier future failed", e);
        }
    }

    void awaitTerminalLockWait(UUID runId, int minimum) {
        Awaitility.await().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(25))
                .untilAsserted(() -> assertTrue(jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM pg_stat_activity WHERE application_name = ? "
                                + "AND backend_type = 'client backend' AND state = 'active' "
                                + "AND wait_event_type = 'Lock'",
                        Integer.class, "xihe-terminal-" + runId) >= minimum,
                        "terminal transaction must be blocked on a row lock"));
    }

    void awaitLockWaiters(int minimum) {
        Awaitility.await().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(25))
                .untilAsserted(() -> assertTrue(jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM pg_stat_activity WHERE backend_type = 'client backend' "
                                + "AND state = 'active' AND wait_event_type = 'Lock'",
                        Integer.class) >= minimum,
                        "expected at least " + minimum + " PostgreSQL lock waiters"));
    }

    static final class LogCapture implements AutoCloseable {
        final ch.qos.logback.classic.Logger logger;
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        LogCapture(Class<?> type) {
            this.logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(type);
            appender.start();
            logger.addAppender(appender);
        }
        boolean saw(String fragment) {
            for (Iterator<ch.qos.logback.classic.spi.ILoggingEvent> it = appender.list.iterator(); it.hasNext();) {
                if (it.next().getFormattedMessage().contains(fragment)) {
                    return true;
                }
            }
            return false;
        }
        @Override
        public void close() {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    record RunFixture(Session session, ChatRun run) {}

    record SpawnFixture(RunFixture parent, RunFixture child,
                                String childAssistantMessageId, String toolCallId) {}
}
