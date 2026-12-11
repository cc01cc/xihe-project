package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.context.service.ContextProjectionService;
import com.cc01cc.p.xihe.cp.context.service.ContextSourceRefreshService;
import com.cc01cc.p.xihe.cp.context.repository.ContextSourceHashRepository;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.runtime.RuntimeContextSourceClient;
import com.cc01cc.p.xihe.cp.runtime.RuntimeContextSourceClient.SourceRead;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PLAN-0340: per-session first inject + replace semantics (workspace hash must not suppress).
 *
 * <p>PLAN-0382: readAgents is three-state (content/absent/error); projections
 * assert the frozen {@code l1_status} enum end-to-end, env facts emit with
 * {@code env_status}, and failure states are fail-closed with explicit marks.
 */
class ContextSourceRefreshServiceTest extends AbstractH2Test {

    private static final String ROOT = UUID.randomUUID().toString();

    @Autowired
    private ContextSourceRefreshService refreshService;

    @Autowired
    private EventStoreService eventStoreService;

    @Autowired
    private ContextProjectionService projectionService;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private ContextSourceHashRepository sourceHashRepository;

    @MockitoBean
    private RuntimeContextSourceClient runtimeContextSourceClient;

    private String refresh(String sessionId, String workspaceId, String userId) {
        return refreshService.refreshForRoot(sessionId, workspaceId, userId, ROOT, true);
    }

    private String refresh(String sessionId, String workspaceId, String userId,
                           boolean refreshRootAgentsMd) {
        return refreshService.refreshForRoot(
                sessionId, workspaceId, userId, ROOT, refreshRootAgentsMd);
    }

    private Workspace createWorkspace(String userId) {
        Workspace ws = TestDataFactory.directAttachWorkspace("test-ws");
        ws = workspaceRepository.save(ws);
        workspaceFixture.bindWorkspaceRole(ws.getId().toString(), userId, WorkspaceRole.OWNER);
        return ws;
    }

    /** PLAN-0382 upgraded git-facts response (has observedAt → env_status computable). */
    private void stubFacts(boolean repository) {
        when(runtimeContextSourceClient.readGitFacts(anyString(), anyString())).thenReturn(Optional.of(Map.of(
                "isRepository", repository,
                "branch", repository ? "main" : "",
                "head", repository ? "abc123" : "",
                "observedAt", "2026-10-01T00:00:00Z",
                "cwd", "/workspace",
                "platform", "linux",
                "shell", "xihe-shell")));
    }

    private List<String> sourceEventTypes(String sessionId) {
        return eventStoreService.read(sessionId, 0L).stream()
                .filter(e -> "context.source_changed".equals(e.getEventType()))
                .map(e -> e.getEventType())
                .toList();
    }

    private String projectedEpochText(String sessionId, String field) {
        ObjectNode context = projectionService.project(sessionId, 0L);
        ObjectNode epoch = (ObjectNode) context.get("epoch");
        if (epoch == null || !epoch.hasNonNull(field)) {
            return null;
        }
        return epoch.get(field).asText();
    }

    private ObjectNode projectedEnvRoot(String sessionId, String rootId) {
        ObjectNode context = projectionService.project(sessionId, 0L);
        ObjectNode epoch = (ObjectNode) context.get("epoch");
        if (epoch == null || !epoch.path("env_roots").isObject()) {
            return null;
        }
        var root = epoch.path("env_roots").get(rootId);
        return root instanceof ObjectNode node ? node : null;
    }

    private long sourceEventCount(String sessionId) {
        return eventStoreService.read(sessionId, 0L).stream()
                .filter(e -> "context.source_changed".equals(e.getEventType()))
                .count();
    }

    @Test
    void perSessionPinsFirstSuccessfulL1ReadAndRetriesTransientFailure() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        stubFacts(false);

        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.error(null))
                .thenReturn(SourceRead.content("Rules v1."))
                .thenReturn(SourceRead.content("Rules v2."));

        String transientFailure = refresh(sessionId, ws.getId().toString(), userId, true);
        assertThat(transientFailure).isEqualTo(ContextSourceRefreshService.L1_UNAVAILABLE);
        assertThat(refreshService.hasSuccessfulSessionL1Snapshot(sessionId, ROOT)).isFalse();

        String firstSuccess = refresh(sessionId, ws.getId().toString(), userId, true);
        assertThat(firstSuccess).isIn(ContextSourceRefreshService.STATUS_CREATED, ContextSourceRefreshService.STATUS_UPDATED);
        assertThat(refreshService.hasSuccessfulSessionL1Snapshot(sessionId, ROOT)).isTrue();
        assertThat(projectedEpochText(sessionId, "l1_rendered")).contains("Rules v1.");

        // per_session reuses the successful CP event snapshot while env still
        // refreshes independently; later Runtime changes do not mutate this Session.
        String reused = refresh(sessionId, ws.getId().toString(), userId, false);
        assertThat(reused).isEqualTo(ContextSourceRefreshService.STATUS_UNCHANGED);
        assertThat(projectedEpochText(sessionId, "l1_rendered")).contains("Rules v1.");
        verify(runtimeContextSourceClient, times(2)).readAgents(anyString(), anyString());
    }

    @Test
    void perSessionPinsExplicitMissingButNotTransientUnavailable() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        stubFacts(false);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.absent())
                .thenReturn(SourceRead.content("late file"));

        assertThat(refresh(sessionId, ws.getId().toString(), userId, true))
                .isEqualTo(ContextSourceRefreshService.L1_MISSING);
        assertThat(refreshService.hasSuccessfulSessionL1Snapshot(sessionId, ROOT)).isTrue();
        refresh(sessionId, ws.getId().toString(), userId, false);
        assertThat(projectedEpochText(sessionId, "l1_status")).isEqualTo(ContextSourceRefreshService.L1_MISSING);
        verify(runtimeContextSourceClient, times(1)).readAgents(anyString(), anyString());
    }

    @Test
    void refreshAgentsMdExistsEmitsSourceChangedEvent() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("You are a helpful assistant."));
        stubFacts(false);

        String status = refresh(sessionId, ws.getId().toString(), userId);

        assertThat(status).isEqualTo(ContextSourceRefreshService.STATUS_CREATED);
        assertThat(sourceEventCount(sessionId)).isEqualTo(1);
        var sourceEvent = eventStoreService.read(sessionId, 0L).stream()
                .filter(e -> "context.source_changed".equals(e.getEventType()))
                .findFirst()
                .orElseThrow();
        assertThat(sourceEvent.getPayload())
                .contains("\"source_hash\"")
                .contains("\"root_id\"")
                .doesNotContain("baseline_hash")
                .doesNotContain("working_root_id");
        // PLAN-0382: content read projects l1_status=ok end-to-end.
        assertThat(projectedEpochText(sessionId, "l1_status")).isEqualTo("ok");
        // Env facts recorded with the frozen status enum (non-repo here).
        assertThat(projectedEpochText(sessionId, "env_status")).isEqualTo("not_repository");
        assertThat(projectedEpochText(sessionId, "env_platform")).isEqualTo("linux");
    }

    @Test
    void refreshAgentsAbsentFileEmitsMissingState() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.absent());
        stubFacts(false);

        String status = refresh(sessionId, ws.getId().toString(), userId);

        // spec §3: found:false is a legal absence — recorded as missing, not an error.
        assertThat(status).isEqualTo(ContextSourceRefreshService.L1_MISSING);
        assertThat(sourceEventCount(sessionId)).isEqualTo(1);
        assertThat(projectedEpochText(sessionId, "l1_status")).isEqualTo("missing");
        assertThat(projectedEpochText(sessionId, "source_hash")).isEmpty();
    }

    @Test
    void absentTwiceDoesNotDuplicateMissingEvent() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.absent());
        stubFacts(false);

        refresh(sessionId, ws.getId().toString(), userId);
        refresh(sessionId, ws.getId().toString(), userId);

        // l1 double rule: (hash empty, status=missing) already projected → skip.
        assertThat(sourceEventCount(sessionId)).isEqualTo(1);
    }

    @Test
    void transportFailureEmitsUnavailableFailClosed() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("Injected rules."));
        stubFacts(false);
        refresh(sessionId, ws.getId().toString(), userId);
        assertThat(projectedEpochText(sessionId, "l1_status")).isEqualTo("ok");

        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.error(null)); // transport
        String status = refresh(sessionId, ws.getId().toString(), userId);

        // Q2=A fail-closed: slot emptied + explicit status, no stale L1.
        assertThat(status).isEqualTo(ContextSourceRefreshService.L1_UNAVAILABLE);
        assertThat(projectedEpochText(sessionId, "l1_status")).isEqualTo("unavailable");
        assertThat(projectedEpochText(sessionId, "source_hash")).isEmpty();
        assertThat(projectedEpochText(sessionId, "l1_rendered")).isEmpty();
    }

    @Test
    void http4xxFailureEmitsFailedStatus() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.error(404)); // 4xx → failed per wire table
        stubFacts(false);

        String status = refresh(sessionId, ws.getId().toString(), userId);

        assertThat(status).isEqualTo(ContextSourceRefreshService.L1_FAILED);
        assertThat(projectedEpochText(sessionId, "l1_status")).isEqualTo("failed");
    }

    @Test
    void markSourceUnavailableClosesFailOpenBypass() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("Injected rules."));
        stubFacts(false);
        refresh(sessionId, ws.getId().toString(), userId);

        // T0.5/B6: ChatController catch path records the failure state explicitly.
        refreshService.markSourceUnavailable(sessionId, ws.getId().toString(), userId, ROOT);

        assertThat(projectedEpochText(sessionId, "l1_status")).isEqualTo("unavailable");
        assertThat(projectedEpochText(sessionId, "l1_rendered")).isEmpty();
    }

    @Test
    void secondSessionWithSameContentStillGetsFirstInject() {
        String userId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("You are a helpful assistant."));
        stubFacts(false);

        String firstSessionId = UUID.randomUUID().toString();
        String first = refresh(firstSessionId, ws.getId().toString(), userId);
        assertThat(first).isEqualTo(ContextSourceRefreshService.STATUS_CREATED);

        String secondSessionId = UUID.randomUUID().toString();
        String second = refresh(secondSessionId, ws.getId().toString(), userId);
        // Workspace hash matches, but session L1 is empty → must inject (I1).
        assertThat(second).isIn(ContextSourceRefreshService.STATUS_CREATED, ContextSourceRefreshService.STATUS_UPDATED);
        assertThat(sourceEventCount(secondSessionId)).isEqualTo(1);
    }

    @Test
    void sameSessionUnchangedDoesNotDuplicateEvent() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("You are a helpful assistant."));
        stubFacts(false);

        String first = refresh(sessionId, ws.getId().toString(), userId);
        assertThat(first).isEqualTo(ContextSourceRefreshService.STATUS_CREATED);
        long afterFirst = sourceEventCount(sessionId);

        String second = refresh(sessionId, ws.getId().toString(), userId);
        assertThat(second).isEqualTo(ContextSourceRefreshService.STATUS_UNCHANGED);
        assertThat(sourceEventCount(sessionId)).isEqualTo(afterFirst);
    }

    @Test
    void changedContentEmitsUpdated() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("You are a helpful assistant."));
        stubFacts(false);
        refresh(sessionId, ws.getId().toString(), userId);

        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("You are a coding assistant."));
        String status = refresh(sessionId, ws.getId().toString(), userId);

        assertThat(status).isEqualTo(ContextSourceRefreshService.STATUS_UPDATED);
    }

    @Test
    void repeatedFactsDoNotDuplicateEnvEvent() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("Rules."));
        stubFacts(false);

        refresh(sessionId, ws.getId().toString(), userId);
        long envEvents = eventStoreService.read(sessionId, 0L).stream()
                .filter(e -> "context.env_updated".equals(e.getEventType()))
                .count();
        assertThat(envEvents).isEqualTo(1);

        refresh(sessionId, ws.getId().toString(), userId);
        long envAfterSecond = eventStoreService.read(sessionId, 0L).stream()
                .filter(e -> "context.env_updated".equals(e.getEventType()))
                .count();
        // idempotency double rule: identical value-set + status → no second event.
        assertThat(envAfterSecond).isEqualTo(envEvents);
    }

    @Test
    void envRecoversToOkAfterRuntimeReturns() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("Rules."));
        stubFacts(true);
        refresh(sessionId, ws.getId().toString(), userId);
        assertThat(projectedEpochText(sessionId, "env_status")).isEqualTo("ok");

        when(runtimeContextSourceClient.readGitFacts(anyString(), anyString())).thenReturn(Optional.empty());
        refresh(sessionId, ws.getId().toString(), userId);
        assertThat(projectedEpochText(sessionId, "env_status")).isEqualTo("unavailable");

        // T3.4: Runtime comes back → status recovers (idempotent flip-back).
        stubFacts(true);
        refresh(sessionId, ws.getId().toString(), userId);
        assertThat(projectedEpochText(sessionId, "env_status")).isEqualTo("ok");
    }

    @Test
    void projectionRebuildIsDeterministic() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("Rules."));
        stubFacts(false);
        refresh(sessionId, ws.getId().toString(), userId);

        // T3.4: projection rebuild (event replay) is deterministic for the
        // epoch/env/source state — metadata.updated_at is a per-call clock
        // (pre-existing design), so compare the epoch subtree only.
        String first = projectionService.project(sessionId, 0L).get("epoch").toString();
        String second = projectionService.project(sessionId, 0L).get("epoch").toString();
        assertThat(second).isEqualTo(first);
    }

    @Test
    void runtimeUnreachableKeepsLastKnownGoodEnvAndFlipsStatus() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("Rules."));
        stubFacts(true);
        refresh(sessionId, ws.getId().toString(), userId);
        assertThat(projectedEpochText(sessionId, "env_status")).isEqualTo("ok");
        String lkgBranch = projectedEpochText(sessionId, "env_branch");

        // Runtime unreachable on the next refresh: values preserved, status flips.
        when(runtimeContextSourceClient.readGitFacts(anyString(), anyString())).thenReturn(Optional.empty());
        refresh(sessionId, ws.getId().toString(), userId);

        assertThat(projectedEpochText(sessionId, "env_status")).isEqualTo("unavailable");
        assertThat(projectedEpochText(sessionId, "env_branch")).isEqualTo(lkgBranch);
        assertThat(projectedEpochText(sessionId, "env_platform")).isEqualTo("linux");
    }

    @Test
    void rootsHaveIndependentL1SnapshotsAndRebuildableCacheRows() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        String rootA = UUID.randomUUID().toString();
        String rootB = UUID.randomUUID().toString();
        stubFacts(false);
        when(runtimeContextSourceClient.readAgents(ws.getId().toString(), rootA))
                .thenReturn(SourceRead.content("root A rules"));
        when(runtimeContextSourceClient.readAgents(ws.getId().toString(), rootB))
                .thenReturn(SourceRead.content("root B rules"));

        assertThat(refreshService.refreshForRoot(
                sessionId, ws.getId().toString(), userId, rootA, true))
                .isEqualTo(ContextSourceRefreshService.STATUS_CREATED);
        assertThat(projectedEpochText(sessionId, "l1_root_id")).isEqualTo(rootA);
        assertThat(projectedEpochText(sessionId, "l1_rendered")).contains("root A rules");

        assertThat(refreshService.refreshForRoot(
                sessionId, ws.getId().toString(), userId, rootB, true))
                .isEqualTo(ContextSourceRefreshService.STATUS_CREATED);
        assertThat(projectedEpochText(sessionId, "l1_root_id")).isEqualTo(rootB);
        assertThat(projectedEpochText(sessionId, "l1_rendered")).contains("root B rules");

        assertThat(sourceHashRepository.findByWorkspaceIdAndRootIdAndSourceKey(
                ws.getId().toString(), rootA, ContextSourceRefreshService.SOURCE_KEY)).isPresent();
        assertThat(sourceHashRepository.findByWorkspaceIdAndRootIdAndSourceKey(
                ws.getId().toString(), rootB, ContextSourceRefreshService.SOURCE_KEY)).isPresent();
        assertThat(sourceHashRepository.findByWorkspaceIdAndRootIdAndSourceKey(
                ws.getId().toString(), rootB, ContextSourceRefreshService.SOURCE_KEY)
                .orElseThrow().getRootId()).isEqualTo(rootB);

        assertThat(refreshService.refreshForRoot(
                sessionId, ws.getId().toString(), userId, rootB, true))
                .isEqualTo(ContextSourceRefreshService.STATUS_UNCHANGED);
    }

    @Test
    void envGitFactsAreStoredForEveryTouchedRootWithoutOverwritingEachOther() {
        String userId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Workspace ws = createWorkspace(userId);
        String rootA = UUID.randomUUID().toString();
        String rootB = UUID.randomUUID().toString();
        when(runtimeContextSourceClient.readAgents(anyString(), anyString()))
                .thenReturn(SourceRead.content("root rules"));
        when(runtimeContextSourceClient.readGitFacts(ws.getId().toString(), rootA))
                .thenReturn(Optional.of(Map.of(
                        "rootId", rootA,
                        "isRepository", true,
                        "branch", "main",
                        "head", "aaaa1111",
                        "observedAt", "2026-12-08T00:00:00Z",
                        "cwd", ".",
                        "platform", "windows",
                        "shell", "pwsh")));
        when(runtimeContextSourceClient.readGitFacts(ws.getId().toString(), rootB))
                .thenReturn(Optional.of(Map.of(
                        "rootId", rootB,
                        "isRepository", true,
                        "branch", "feature/root-b",
                        "head", "bbbb2222",
                        "observedAt", "2026-12-08T00:01:00Z",
                        "cwd", ".",
                        "platform", "linux",
                        "shell", "bash")));

        refreshService.refreshForRoot(sessionId, ws.getId().toString(), userId, rootA, true);
        refreshService.refreshForRoot(sessionId, ws.getId().toString(), userId, rootB, true);

        ObjectNode envA = projectedEnvRoot(sessionId, rootA);
        ObjectNode envB = projectedEnvRoot(sessionId, rootB);
        assertThat(envA).isNotNull();
        assertThat(envB).isNotNull();
        assertThat(envA.path("branch").asText()).isEqualTo("main");
        assertThat(envA.path("platform").asText()).isEqualTo("windows");
        assertThat(envB.path("branch").asText()).isEqualTo("feature/root-b");
        assertThat(envB.path("platform").asText()).isEqualTo("linux");
        assertThat(projectedEpochText(sessionId, "env_branch")).isEqualTo("feature/root-b");
    }
}
