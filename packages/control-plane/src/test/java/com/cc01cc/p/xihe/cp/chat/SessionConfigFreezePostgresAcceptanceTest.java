package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry;
import com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.config.entity.ConfigLayerBoundsEntity;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionConfigOverrideEntity;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.config.repository.ConfigLayerBoundsRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionConfigOverrideRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkingRootService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1882: the Session bounded value, the frozen Run copy and the continuation child on one
 * real PostgreSQL database.
 *
 * <p>The existing clamp tests use mocks. This acceptance fixture proves the persisted path:
 * instance max 500000 ∩ workspace max 800000 clamps a previously stored Session desired value of
 * 1000000; raising the layers restores 800000, then 1000000; the HTTP write face keeps its
 * 400/409 contracts; and a Run/continuation keeps the value frozen at its admission point.</p>
 */
class SessionConfigFreezePostgresAcceptanceTest extends AbstractIntegrationTest {

    private static final String KEY = "agent-config.runMaxTokens";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Autowired
    private UserRepository users;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private SessionRepository sessions;

    @Autowired
    private ChatRunRepository runs;

    @Autowired
    private ConfigLayerBoundsRepository bounds;

    @Autowired
    private SessionConfigOverrideRepository overrides;

    @Autowired
    private WorkspaceRootRepository workspaceRoots;

    @Autowired
    private SessionConfigSnapshotService snapshots;
    @Autowired
    private ConfigKeyRegistry registry;

    private User user;
    private Workspace workspace;
    private Session session;
    private ConfigLayerBoundsEntity instanceBound;
    private ConfigLayerBoundsEntity workspaceBound;
    private WorkspaceRoot workspaceRoot;
    private String token;

    @BeforeEach
    void createBoundedSession() {
        user = users.saveAndFlush(new User(
                "task-1882-" + UUID.randomUUID() + "@test.local", "hash", "task-1882"));
        workspace = workspaceFixture.createOwnedWorkspace(
                "task-1882 config freeze", user.getId().toString());
        instanceBound = upsertBound("instance", "-", 500_000);
        workspaceBound = upsertBound("workspace", workspace.getId().toString(), 800_000);
        // task-2088: createOwnedWorkspace already materializes the default root (position 0,
        // same host path). Inserting a second one violates uq_workspace_roots_active_path.
        workspaceRoot = workspaceRoots.findById(workspace.getDefaultWorkingRootId())
                .orElseThrow(() -> new IllegalStateException(
                        "fixture workspace has no default working root"));

        session = new Session(workspace.getId().toString(), user.getId().toString(),
                "task-1882 config freeze");
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(snapshots.compute(
                user.getId().toString(), workspace.getId().toString()));
        session = sessions.saveAndFlush(session);
        token = TestDataFactory.createWorkspaceToken(
                user.getId().toString(), user.getEmail(), "USER", workspace.getId().toString(), 0);
    }

    @Test
    void boundsClampTheStoredDesiredValueAndTheRunKeepsItsAdmissionCopy() {
        assertEquals(409, patchConfig(session.getId().toString(), "stale-digest", "1000000"));
        assertEquals(400, patchConfig(session.getId().toString(),
                session.getConfigSnapshot().path("digest").asText(), "1000000"));

        SessionConfigOverrideEntity desired = new SessionConfigOverrideEntity();
        desired.setSessionId(session.getId());
        desired.setConfigKey(KEY);
        desired.setValue("1000000");
        desired.setUpdatedBy(user.getId().toString());
        overrides.saveAndFlush(desired);

        JsonNode clamped = snapshots.compute(
                user.getId().toString(), workspace.getId().toString(), session.getId());
        assertValue(clamped, "500000", "1000000", true, "500000");
        assertTrue(clamped.path("values").path(KEY).path("bounds").path("sources").toString()
                .contains("instance"));
        assertTrue(clamped.path("values").path(KEY).path("bounds").path("sources").toString()
                .contains("workspace:" + workspace.getId()));
        persistSessionSnapshot(clamped);

        ChatRun parent = new ChatRun(UUID.randomUUID().toString(), session.getId().toString(),
                user.getId().toString(), workspace.getId().toString(),
                "task-1882-parent-" + UUID.randomUUID(), "a".repeat(64),
                "provider", "model", "none", "accepted");
        parent.setConfigSnapshot(clamped);
        parent.getWorkingRoot().setRootId(workspaceRoot.getId());
        parent.getWorkingRoot().setHostPath(workspaceRoot.getHostPath());
        parent.getWorkingRoot().setSource(WorkingRootService.SOURCE_WORKSPACE_DEFAULT);
        parent.getWorkingRoot().setResolvedAt(Instant.now());
        parent = runs.saveAndFlush(parent);

        instanceBound.setMaxValue(new java.math.BigDecimal("900000"));
        bounds.saveAndFlush(instanceBound);
        JsonNode relaxedByInstance = snapshots.compute(
                user.getId().toString(), workspace.getId().toString(), session.getId());
        assertValue(relaxedByInstance, "800000", "1000000", true, "800000");
        persistSessionSnapshot(relaxedByInstance);

        ChatRun frozenParent = runs.findById(parent.getId()).orElseThrow();
        assertEquals("500000", frozenParent.getConfigSnapshot()
                .path("values").path(KEY).path("v").asText());
        assertEquals("1000000", frozenParent.getConfigSnapshot()
                .path("values").path(KEY).path("desired").asText());

        bounds.delete(workspaceBound);
        bounds.flush();
        instanceBound.setMaxValue(new java.math.BigDecimal("1500000"));
        bounds.saveAndFlush(instanceBound);
        JsonNode restored = snapshots.compute(
                user.getId().toString(), workspace.getId().toString(), session.getId());
        assertValue(restored, "1000000", "1000000", false, "1500000");
        persistSessionSnapshot(restored);

        ChatRun child = new ChatRun(UUID.randomUUID().toString(), session.getId().toString(),
                user.getId().toString(), workspace.getId().toString(),
                "task-1882-child-" + UUID.randomUUID(), "b".repeat(64),
                "provider", "model", "none", "accepted");
        RunConfigFreeze.inherit(child, frozenParent);
        assertEquals(frozenParent.getConfigSnapshot(), child.getConfigSnapshot());
        assertNotSame(frozenParent.getConfigSnapshot(), child.getConfigSnapshot());
        ChatRun persistedChild = runs.saveAndFlush(child);
        ChatRun reloadedChild = runs.findById(persistedChild.getId()).orElseThrow();
        assertEquals("500000", reloadedChild.getConfigSnapshot()
                .path("values").path(KEY).path("v").asText());
        assertEquals("1000000", reloadedChild.getConfigSnapshot()
                .path("values").path(KEY).path("desired").asText());
    }

    @Test
    void removedCreationAndApprovalKeysAreNeitherSessionSurfaceNorWritable() {
        for (String key : java.util.List.of(
                "approval-policy.mode",
                "approval-policy.askActionClasses",
                "context-templates.defaultTemplate",
                "context-templates.providerModelDefaults",
                "context-templates.templates",
                "context-templates.userDefault",
                "agent-config.defaultAgentPrincipalId",
                "agent-config.defaultParticipants",
                "agent-config.presets",
                "agent-config.templates",
                "model-config.templates",
                "model-config.connectionDefaultTemplates",
                "model-config.providerModelBindings",
                "rag.topK")) {
            int dot = key.indexOf('.');
            assertFalse(registry.sessionSurface(key.substring(0, dot), key.substring(dot + 1)),
                    key + " must not be part of the Session surface");
            assertFalse(registry.sessionOverridable(key.substring(0, dot), key.substring(dot + 1)),
                    key + " must not be Session-overridable");
        }

        JsonNode snapshot = snapshots.compute(
                user.getId().toString(), workspace.getId().toString(), session.getId());
        for (String key : java.util.List.of(
                "approval-policy.mode",
                "approval-policy.askActionClasses",
                "context-templates.defaultTemplate",
                "agent-config.defaultParticipants",
                "agent-config.defaultAgentPrincipalId",
                "model-config.templates",
                "rag.topK")) {
            assertFalse(snapshot.path("values").has(key),
                    key + " must not be written to the Session snapshot");
        }

        assertEquals(400, patchValue(session.getId().toString(),
                session.getConfigSnapshot().path("digest").asText(),
                "approval-policy.mode", "auto"));
    }

    private ConfigLayerBoundsEntity upsertBound(String layer, String scopeId, long max) {
        ConfigLayerBoundsEntity entity = bounds
                .findByLayerAndScopeIdAndConfigKey(layer, scopeId, KEY)
                .orElseGet(ConfigLayerBoundsEntity::new);
        entity.setLayer(layer);
        entity.setScopeId(scopeId);
        entity.setConfigKey(KEY);
        entity.setMaxValue(java.math.BigDecimal.valueOf(max));
        entity.setMode("reject");
        entity.setRevision(1L);
        entity.setUpdatedBy("task-1882");
        return bounds.saveAndFlush(entity);
    }

    private void persistSessionSnapshot(JsonNode snapshot) {
        session.setConfigSnapshot(snapshot);
        sessions.saveAndFlush(session);
        JsonNode persisted = sessions.findById(session.getId()).orElseThrow().getConfigSnapshot();
        assertEquals(snapshot.path("digest").asText(), persisted.path("digest").asText());
    }

    private void assertValue(JsonNode snapshot, String value, String desired, boolean clamped,
                             String max) {
        JsonNode entry = snapshot.path("values").path(KEY);
        assertEquals(value, entry.path("v").asText());
        assertEquals(desired, entry.path("desired").asText());
        assertEquals(clamped, entry.path("clamped").asBoolean());
        assertFalse(entry.path("boundsRevision").asText().isBlank());
        assertEquals(0, entry.path("bounds").path("max").decimalValue()
                .compareTo(new java.math.BigDecimal(max)));
    }

    private int patchConfig(String sessionId, String digest, String value) {
        return patchValue(sessionId, digest, KEY, value);
    }

    private int patchValue(String sessionId, String digest, String key, String value) {
        String body = "{\"values\":{\"" + key + "\":\"" + value + "\"},\"digest\":\""
                + digest + "\"}";
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(url("/api/v1/sessions/" + sessionId + "/config")))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("PATCH session config failed", failure);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("PATCH session config failed", failure);
        }
    }
}
