package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.files.FileBindingService;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import tools.jackson.databind.ObjectMapper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
abstract class FollowUpQueuePostgresIntegrationTestBase extends AbstractIntegrationTest {
    @Autowired
    FollowUpQueueService queueService;

    @Autowired
    UserRepository userRepository;

    @Autowired
    WorkspaceRepository workspaceRepository;

    @Autowired
    SessionRepository sessionRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository sessionParticipantRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;

    @Autowired
    com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;

    @Autowired
    ChatRunRepository chatRunRepository;

    @Autowired
    SessionFollowUpItemRepository followUpItemRepository;

    @Autowired
    MessageRepository messageRepository;

    @Autowired
    AgentPrincipalRepository agentPrincipalRepository;

    @Autowired
    WorkspaceAgentRepository workspaceAgentRepository;

    @Autowired
    WorkspaceFixture workspaceFixture;

    @Autowired
    ChatSubmissionService chatSubmissionService;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    BranchPathService branchPathService;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    ConfigurableApplicationContext applicationContext;

    @Autowired
    FileStorageService fileStorageService;

    @Autowired
    FileBindingService fileBindingService;

    Fixture fixture() {
        User user = userRepository.saveAndFlush(new User("follow-up-" + UUID.randomUUID() + "@test.com", "hash", "Follow-up test"));
        String userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Follow-up " + UUID.randomUUID(), userId);
        String workspaceId = workspace.getId().toString();
        Session session = new Session(workspaceId, userId, "Follow-up session");
        session.setId(UUID.randomUUID());
        ChatBindingTestSupport.bindNewChatConnection(session, providerConnectionRepository, apiRequestTemplates, userId);
        Session persisted = sessionRepository.saveAndFlush(session);
        return new Fixture(userId, workspaceId, persisted.getId().toString());
    }

    Fixture boundFixture() {
        User user = userRepository.saveAndFlush(new User("follow-up-bound-" + UUID.randomUUID() + "@test.com", "hash", "Follow-up test"));
        String userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Follow-up " + UUID.randomUUID(), userId);
        String workspaceId = workspace.getId().toString();
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Follow-up admission principal");
        principal.setCreatedByUserId(userId);
        var principalSnapshot = objectMapper.createObjectNode();
        principalSnapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(principalSnapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(
                principal.getId().toString(), workspaceId, objectMapper.createArrayNode()));
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        Session session = new Session(workspaceId, userId, "Follow-up session");
        session.setId(UUID.randomUUID());
        ChatBindingTestSupport.bindNewChatConnection(session, providerConnectionRepository, apiRequestTemplates, userId);
        Session persisted = sessionRepository.saveAndFlush(session);
        bindPrimaryParticipant(persisted.getId().toString(), principal.getId().toString());
        return new Fixture(userId, workspaceId, persisted.getId().toString());
    }

    String activeRun(Fixture fixture) {
        String runId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(new ChatRun(runId, fixture.sessionId(), fixture.userId(),
                fixture.workspaceId(), "parent-" + UUID.randomUUID(), "a".repeat(64),
                "test-provider", "test-model", "none", "running"));
        return runId;
    }

    static void withTenant(Fixture fixture, Runnable action) {
        TenantContext.setUserId(fixture.userId());
        TenantContext.setWorkspaceId(fixture.workspaceId());
        try {
            action.run();
        } finally {
            TenantContext.clear();
        }
    }

    RaceFixture raceFixture(String suffix) {
        Fixture fixture = boundFixture();
        String parentRunId = activeRun(fixture);
        String branchId = branchPathService.ensureRootBranchId(fixture.sessionId());
        String queueKey = "race-" + suffix;
        withTenant(fixture, () -> queueService.enqueue(fixture.sessionId(), fixture.userId(),
                fixture.workspaceId(), queueKey, new FollowUpCreateRequest(
                        "race " + suffix, List.of(), branchId, null, null, null)));
        ChatRun parent = chatRunRepository.findById(UUID.fromString(parentRunId)).orElseThrow();
        parent.setStatus("succeeded");
        chatRunRepository.saveAndFlush(parent);
        var row = followUpItemRepository.findBySessionIdAndIdempotencyKey(fixture.sessionId(), queueKey)
                .orElseThrow();
        return new RaceFixture(fixture, row.getId(), UUID.randomUUID());
    }

    FollowUpQueueService.ChildAdmission childAdmission(Fixture fixture, UUID childRunId,
                                                               FollowUpQueueService.AdmissionContext context) {
        Session session = context.session();
        var item = context.item();
        ChatSubmissionService.Submission created = chatSubmissionService.createFollowUp(
                childRunId.toString(), fixture.sessionId(), fixture.userId(), fixture.workspaceId(),
                item.getBranchId().toString(), item.getIdempotencyKey(), "child-request-hash",
                "test-provider", "test-model", item.getToolMode(),
                session.getProviderConnectionId(), session.getConnectionRevision(),
                "follow-up-test-lease", UUID.randomUUID().toString(), item.getContent(), "[]",
                context.attachments().fileIds(), null);
        return new FollowUpQueueService.ChildAdmission(
                created.run().getId(), created.userMessage().getId());
    }

    void awaitSessionLockWait() {
        Awaitility.await().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(25))
                .untilAsserted(() -> assertTrue(jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM pg_stat_activity WHERE pid <> pg_backend_pid() "
                                + "AND state = 'active' AND wait_event_type = 'Lock' "
                                + "AND query ILIKE '%sessions%'",
                        Integer.class) > 0,
                        "the contender must be blocked on the Session row lock"));
    }

    AutoCloseable captureWakesInto(List<String> woken) {
        ApplicationListener<ApplicationEvent> listener = event -> {
            if (event instanceof PayloadApplicationEvent<?> payload
                    && payload.getPayload() instanceof FollowUpQueueWakeupEvent wake) {
                woken.add(wake.sessionId());
            }
        };
        applicationContext.addApplicationListener(listener);
        return () -> applicationContext.removeApplicationListener(listener);
    }

    List<String> recoverAndCaptureWakes() {
        List<String> woken = new ArrayList<>();
        try (AutoCloseable wakeCapture = captureWakesInto(woken)) {
            queueService.recoverQueueOnStartup(new ApplicationReadyEvent(
                    new SpringApplication(), new String[0], applicationContext, Duration.ZERO));
        } catch (Exception recoveryFailure) {
            throw new IllegalStateException("startup recovery raised an exception", recoveryFailure);
        }
        return woken;
    }

    FollowUpQueueSnapshot snapshotAs(Fixture fixture) {
        TenantContext.setUserId(fixture.userId());
        TenantContext.setWorkspaceId(fixture.workspaceId());
        try {
            return queueService.snapshot(fixture.sessionId(), fixture.userId(), fixture.workspaceId());
        } finally {
            TenantContext.clear();
        }
    }

    long runsFor(Fixture fixture) {
        return chatRunRepository.findAll().stream()
                .filter(run -> fixture.sessionId().equals(run.getSessionId()))
                .count();
    }

    static void awaitLatch(CountDownLatch latch, String label) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException(label + " timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(label + " was interrupted", interrupted);
        }
    }

    record Fixture(String userId, String workspaceId, String sessionId) {}

    record RaceFixture(Fixture fixture, UUID itemId, UUID childRunId) {}

    static final class RollbackProbe extends RuntimeException {}
}
