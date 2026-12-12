package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadService;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GrantPrincipalPathResolverTest {
    @Test
    void missingInvocationYieldsEmptyVerdictWithoutTouchingLegacyOperationRecord() {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        UUID toolCallId = UUID.randomUUID();
        SessionReadService sessionReadService = mock(SessionReadService.class);
        ChatRunStatusReadService chatRunStatusReadService = mock(ChatRunStatusReadService.class);
        McpInvocationService mcpInvocationService = mock(McpInvocationService.class);
        when(mcpInvocationService.findAgentInvocationContext(runId.toString(), toolCallId.toString()))
                .thenReturn(Optional.empty());
        GrantPrincipalPathResolver resolver = new GrantPrincipalPathResolver(
                sessionReadService, chatRunStatusReadService, mcpInvocationService);
        assertEquals(Optional.empty(), resolver.validateAgentInvocationContext(
                userId.toString(), workspaceId.toString(), sessionId.toString(), runId.toString(),
                toolCallId.toString(), "read_file"));
    }
    @Test
    void activeInScopeInvocationPassesAndCrossUserFailsClosed() {
        UUID userId = UUID.randomUUID();
        UUID otherUserId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        UUID toolCallId = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        SessionReadService sessionReadService = mock(SessionReadService.class);
        ChatRunStatusReadService chatRunStatusReadService = mock(ChatRunStatusReadService.class);
        McpInvocationService mcpInvocationService = mock(McpInvocationService.class);
        Session session = new Session(workspaceId.toString(), userId.toString(), "test");
        session.setId(sessionId);
        SessionReadService.SessionPathView sessionView = new SessionReadService.SessionPathView(
                session.getId(), session.getUserId(), session.getWorkspaceId(),
                principalId.toString(), session.getSpawnedFromSessionId(),
                session.getSpawnedFromRunId(), session.getSpawnedAt(), session.getKind());
        when(sessionReadService.findById(sessionId)).thenReturn(Optional.of(sessionView));
        ChatRun run = new ChatRun(runId.toString(), sessionId.toString(), userId.toString(),
                workspaceId.toString(), "request", "hash", "provider", "model", "workspace", "running");
        ChatRunStatusReadService.ChatRunStatusView runView = new ChatRunStatusReadService.ChatRunStatusView(
                run.getId(), run.getStatus(), run.getSessionId(), run.getUserId(),
                run.getWorkspaceId(), run.getCreatedAt(), run.getUpdatedAt());
        when(chatRunStatusReadService.findById(runId)).thenReturn(Optional.of(runView));
        com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation invocation =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation();
        invocation.setId(UUID.randomUUID());
        invocation.setRunId(runId.toString());
        invocation.setSessionId(sessionId.toString());
        invocation.setWorkspaceId(workspaceId.toString());
        invocation.setUserId(userId.toString());
        invocation.setToolCallId(toolCallId.toString());
        invocation.setToolName("read_file");
        invocation.setSource("agent");
        invocation.setStatus("active");
        when(mcpInvocationService.findAgentInvocationContext(runId.toString(), toolCallId.toString()))
                .thenReturn(Optional.of(new McpInvocationService.InvocationContextView(
                        invocation.getStatus(), invocation.getSessionId(), invocation.getUserId(),
                        invocation.getWorkspaceId(), invocation.getRunId(), invocation.getToolName())));
        GrantPrincipalPathResolver resolver = new GrantPrincipalPathResolver(
                sessionReadService, chatRunStatusReadService, mcpInvocationService);
        assertEquals(Optional.of(Boolean.TRUE), resolver.validateAgentInvocationContext(
                userId.toString(), workspaceId.toString(), sessionId.toString(), runId.toString(),
                toolCallId.toString(), "read_file"));
        assertThrows(IllegalArgumentException.class, () -> resolver.validateAgentInvocationContext(
                otherUserId.toString(), workspaceId.toString(), sessionId.toString(), runId.toString(),
                toolCallId.toString(), "read_file"));
    }
    private static final UUID OWNER = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID OTHER_USER = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID WS = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID OTHER_WS = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final Instant SPAWNED_AT = Instant.parse("2026-11-18T00:00:00Z");
    private static SessionReadService.SessionPathView node(UUID id, UUID userId, UUID workspaceId,
                                                           UUID principalId, UUID parentSessionId,
                                                           UUID parentRunId, String kind) {
        return new SessionReadService.SessionPathView(id, userId.toString(), workspaceId.toString(),
                principalId == null ? null : principalId.toString(), parentSessionId, parentRunId,
                kind == null ? null : SPAWNED_AT, kind);
    }
    private static ChatRunStatusReadService.ChatRunStatusView run(UUID runId, UUID sessionId) {
        return new ChatRunStatusReadService.ChatRunStatusView(runId, "running", sessionId.toString(),
                OWNER.toString(), WS.toString(), SPAWNED_AT, SPAWNED_AT);
    }
    private static GrantPrincipalPathResolver resolverOf(
            Map<UUID, SessionReadService.SessionPathView> sessions,
            Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs) {
        SessionReadService sessionReadService = mock(SessionReadService.class);
        ChatRunStatusReadService chatRunStatusReadService = mock(ChatRunStatusReadService.class);
        when(sessionReadService.findById(any()))
                .thenAnswer(call -> Optional.ofNullable(sessions.get(call.<UUID>getArgument(0))));
        when(chatRunStatusReadService.findById(any()))
                .thenAnswer(call -> Optional.ofNullable(runs.get(call.<UUID>getArgument(0))));
        return new GrantPrincipalPathResolver(sessionReadService, chatRunStatusReadService,
                mock(McpInvocationService.class));
    }
    private static List<UUID> pathIds(GrantPrincipalPathResolver.AgentPath path) {
        return path.sessionPath().stream().map(SessionReadService.SessionPathView::id).toList();
    }
    @Test
    void crossPrincipalSpawnChainResolvesToTheLeafPrincipalAndKeepsEveryAncestor() {
        UUID rootId = UUID.randomUUID();
        UUID childId = UUID.randomUUID();
        UUID grandId = UUID.randomUUID();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID p3 = UUID.randomUUID();
        UUID runA = UUID.randomUUID();
        UUID runB = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> sessions = Map.of(
                rootId, node(rootId, OWNER, WS, p1, null, null, null),
                childId, node(childId, OWNER, WS, p2, rootId, runA, Session.KIND_SPAWN),
                grandId, node(grandId, OWNER, WS, p3, childId, runB, Session.KIND_SPAWN));
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs = Map.of(
                runA, run(runA, rootId),
                runB, run(runB, childId));
        GrantPrincipalPathResolver.AgentPath path = resolverOf(sessions, runs)
                .resolveAgent(OWNER.toString(), WS.toString(), grandId.toString());
        assertEquals(p3, path.principalId(),
                "D-1865: the identity stays the leaf's own PRIMARY, never an ancestor's");
        assertEquals(List.of(rootId, childId, grandId), pathIds(path),
                "every ancestor Session still joins the path, because each frozen cap narrows the leaf");
    }
    @Test
    void runResponderOverridesTheLeafPrimaryWithoutChangingThePermissionPath() {
        UUID rootId = UUID.randomUUID();
        UUID childId = UUID.randomUUID();
        UUID primary = UUID.randomUUID();
        UUID responder = UUID.randomUUID();
        UUID parentRun = UUID.randomUUID();
        UUID responderParticipant = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> sessions = Map.of(
                rootId, node(rootId, OWNER, WS, primary, null, null, null),
                childId, node(childId, OWNER, WS, primary, rootId, parentRun, Session.KIND_SPAWN));
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs =
                Map.of(parentRun, run(parentRun, rootId));
        GrantPrincipalPathResolver.AgentPath path = resolverOf(sessions, runs).resolveAgent(
                OWNER.toString(), WS.toString(), childId.toString(), responder.toString(),
                responderParticipant.toString());
        assertEquals(responder, path.principalId(),
                "the run's responder is the effective identity, even when it differs from the PRIMARY");
        assertEquals(List.of(rootId, childId), pathIds(path),
                "the PRIMARY path still supplies every ceiling; only the leaf identity changes");
    }
    @Test
    void malformedRunResponderFailsClosedInsteadOfFallingBackToTheLeafPrimary() {
        UUID leafId = UUID.randomUUID();
        UUID primary = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> sessions = Map.of(
                leafId, node(leafId, OWNER, WS, primary, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> resolverOf(sessions, Map.of()).resolveAgent(
                OWNER.toString(), WS.toString(), leafId.toString(), "not-a-uuid",
                UUID.randomUUID().toString()));
    }
    @Test
    void crossPrincipalChildOfASinglePrincipalChainResolves() {
        UUID rootId = UUID.randomUUID();
        UUID childId = UUID.randomUUID();
        UUID grandId = UUID.randomUUID();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID runA = UUID.randomUUID();
        UUID runB = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> sessions = Map.of(
                rootId, node(rootId, OWNER, WS, p1, null, null, null),
                childId, node(childId, OWNER, WS, p1, rootId, runA, Session.KIND_SPAWN),
                grandId, node(grandId, OWNER, WS, p2, childId, runB, Session.KIND_SPAWN));
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs = Map.of(
                runA, run(runA, rootId),
                runB, run(runB, childId));
        GrantPrincipalPathResolver.AgentPath path = resolverOf(sessions, runs)
                .resolveAgent(OWNER.toString(), WS.toString(), grandId.toString());
        assertEquals(p2, path.principalId());
        assertEquals(3, path.sessionPath().size());
    }
    @Test
    void singlePrincipalChainResolvesExactlyAsBeforeTheFix() {
        UUID rootId = UUID.randomUUID();
        UUID childId = UUID.randomUUID();
        UUID grandId = UUID.randomUUID();
        UUID only = UUID.randomUUID();
        UUID runA = UUID.randomUUID();
        UUID runB = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> sessions = Map.of(
                rootId, node(rootId, OWNER, WS, only, null, null, null),
                childId, node(childId, OWNER, WS, only, rootId, runA, Session.KIND_SPAWN),
                grandId, node(grandId, OWNER, WS, only, childId, runB, Session.KIND_SPAWN));
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs = Map.of(
                runA, run(runA, rootId),
                runB, run(runB, childId));
        GrantPrincipalPathResolver resolver = resolverOf(sessions, runs);
        assertEquals(List.of(rootId), pathIds(
                resolver.resolveAgent(OWNER.toString(), WS.toString(), rootId.toString())));
        assertEquals(List.of(rootId, childId), pathIds(
                resolver.resolveAgent(OWNER.toString(), WS.toString(), childId.toString())));
        GrantPrincipalPathResolver.AgentPath deep =
                resolver.resolveAgent(OWNER.toString(), WS.toString(), grandId.toString());
        assertEquals(only, deep.principalId());
        assertEquals(List.of(rootId, childId, grandId), pathIds(deep));
    }
    @Test
    void crossPrincipalForkStillStopsAtItsOwnPermissionRoot() {
        UUID sourceId = UUID.randomUUID();
        UUID forkId = UUID.randomUUID();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID sourceRun = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> sessions = Map.of(
                sourceId, node(sourceId, OWNER, WS, p1, null, null, null),
                forkId, node(forkId, OWNER, WS, p2, sourceId, sourceRun, Session.KIND_FORK));
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs = Map.of(
                sourceRun, run(sourceRun, sourceId));
        GrantPrincipalPathResolver.AgentPath path = resolverOf(sessions, runs)
                .resolveAgent(OWNER.toString(), WS.toString(), forkId.toString());
        assertEquals(p2, path.principalId());
        assertEquals(List.of(forkId), pathIds(path),
                "spec §3.2: a fork does not inherit the source's permission path");
    }
    @Test
    void crossPrincipalChainStillFailsClosedOnForeignUserOrWorkspace() {
        UUID rootId = UUID.randomUUID();
        UUID childId = UUID.randomUUID();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID runA = UUID.randomUUID();
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs = Map.of(runA, run(runA, rootId));
        Map<UUID, SessionReadService.SessionPathView> foreignUser = Map.of(
                rootId, node(rootId, OTHER_USER, WS, p1, null, null, null),
                childId, node(childId, OWNER, WS, p2, rootId, runA, Session.KIND_SPAWN));
        GrantPrincipalPathResolver userResolver = resolverOf(foreignUser, runs);
        assertThrows(IllegalArgumentException.class, () -> userResolver
                .resolveAgent(OWNER.toString(), WS.toString(), childId.toString()),
                "the tenant relaxation must not reach across users");
        Map<UUID, SessionReadService.SessionPathView> foreignWorkspace = Map.of(
                rootId, node(rootId, OWNER, OTHER_WS, p1, null, null, null),
                childId, node(childId, OWNER, WS, p2, rootId, runA, Session.KIND_SPAWN));
        GrantPrincipalPathResolver workspaceResolver = resolverOf(foreignWorkspace, runs);
        assertThrows(IllegalArgumentException.class, () -> workspaceResolver
                .resolveAgent(OWNER.toString(), WS.toString(), childId.toString()),
                "the tenant relaxation must not reach across Workspaces");
    }
    @Test
    void crossPrincipalChainStillFailsClosedOnIncompleteLineage() {
        UUID rootId = UUID.randomUUID();
        UUID childId = UUID.randomUUID();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID runA = UUID.randomUUID();
        SessionReadService.SessionPathView child =
                node(childId, OWNER, WS, p2, rootId, runA, Session.KIND_SPAWN);
        GrantPrincipalPathResolver missingRun = resolverOf(Map.of(childId, child), Map.of());
        assertThrows(IllegalArgumentException.class,
                () -> missingRun.resolveAgent(OWNER.toString(), WS.toString(), childId.toString()));
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs = new HashMap<>();
        runs.put(runA, run(runA, rootId));
        GrantPrincipalPathResolver missingSession = resolverOf(Map.of(childId, child), runs);
        assertThrows(IllegalArgumentException.class,
                () -> missingSession.resolveAgent(OWNER.toString(), WS.toString(), childId.toString()));
        UUID unrelatedRun = UUID.randomUUID();
        UUID forgedParent = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> forged = Map.of(
                rootId, node(rootId, OWNER, WS, p1, null, null, null),
                childId, node(childId, OWNER, WS, p2, rootId, unrelatedRun, Session.KIND_SPAWN));
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> forgedRuns = Map.of(
                unrelatedRun, run(unrelatedRun, forgedParent));
        GrantPrincipalPathResolver forgedResolver = resolverOf(forged, forgedRuns);
        assertThrows(IllegalArgumentException.class,
                () -> forgedResolver.resolveAgent(OWNER.toString(), WS.toString(), childId.toString()),
                "dropping principal equality must not drop the provenance cross-check");
        UUID forkId = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> forkSessions = Map.of(
                rootId, node(rootId, OWNER, WS, p1, null, null, null),
                forkId, node(forkId, OWNER, WS, p2, rootId, runA, Session.KIND_FORK));
        GrantPrincipalPathResolver halfSource = resolverOf(forkSessions, Map.of());
        assertThrows(IllegalArgumentException.class,
                () -> halfSource.resolveAgent(OWNER.toString(), WS.toString(), forkId.toString()));
    }
    @Test
    void crossPrincipalChainStillFailsClosedOnCyclesAndMissingIdentities() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID runA = UUID.randomUUID();
        UUID runB = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> cycle = Map.of(
                a, node(a, OWNER, WS, p1, b, runB, Session.KIND_SPAWN),
                b, node(b, OWNER, WS, p2, a, runA, Session.KIND_SPAWN));
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> cycleRuns = Map.of(
                runA, run(runA, b),
                runB, run(runB, a));
        GrantPrincipalPathResolver cycleResolver = resolverOf(cycle, cycleRuns);
        assertThrows(IllegalArgumentException.class,
                () -> cycleResolver.resolveAgent(OWNER.toString(), WS.toString(), a.toString()),
                "the cycle guard must not be relaxed together with principal equality");
        UUID orphanId = UUID.randomUUID();
        GrantPrincipalPathResolver noLeaf = resolverOf(Map.of(
                orphanId, node(orphanId, OWNER, WS, null, null, null, null)), Map.of());
        assertThrows(IllegalArgumentException.class,
                () -> noLeaf.resolveAgent(OWNER.toString(), WS.toString(), orphanId.toString()));
        UUID rootId = UUID.randomUUID();
        UUID childId = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> ancestorless = Map.of(
                rootId, node(rootId, OWNER, WS, null, null, null, null),
                childId, node(childId, OWNER, WS, p2, rootId, runA, Session.KIND_SPAWN));
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs = Map.of(runA, run(runA, rootId));
        GrantPrincipalPathResolver noAncestor = resolverOf(ancestorless, runs);
        assertThrows(IllegalArgumentException.class,
                () -> noAncestor.resolveAgent(OWNER.toString(), WS.toString(), childId.toString()));
    }
    @Test
    void toolBoundaryAdmitsToolCallsOfACrossPrincipalChildSession() {
        UUID rootId = UUID.randomUUID();
        UUID childId = UUID.randomUUID();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID parentRun = UUID.randomUUID();
        UUID childRun = UUID.randomUUID();
        UUID toolCall = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> sessions = Map.of(
                rootId, node(rootId, OWNER, WS, p1, null, null, null),
                childId, node(childId, OWNER, WS, p2, rootId, parentRun, Session.KIND_SPAWN));
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs = Map.of(
                parentRun, run(parentRun, rootId),
                childRun, run(childRun, childId));
        McpInvocationService mcpInvocationService = mock(McpInvocationService.class);
        when(mcpInvocationService.findAgentInvocationContext(childRun.toString(), toolCall.toString()))
                .thenReturn(Optional.of(new McpInvocationService.InvocationContextView("active",
                        childId.toString(), OWNER.toString(), WS.toString(), childRun.toString(),
                        "read_file")));
        SessionReadService sessionReadService = mock(SessionReadService.class);
        ChatRunStatusReadService chatRunStatusReadService = mock(ChatRunStatusReadService.class);
        when(sessionReadService.findById(any()))
                .thenAnswer(call -> Optional.ofNullable(sessions.get(call.<UUID>getArgument(0))));
        when(chatRunStatusReadService.findById(any()))
                .thenAnswer(call -> Optional.ofNullable(runs.get(call.<UUID>getArgument(0))));
        GrantPrincipalPathResolver resolver = new GrantPrincipalPathResolver(
                sessionReadService, chatRunStatusReadService, mcpInvocationService);
        assertEquals(Optional.of(Boolean.TRUE), resolver.validateAgentInvocationContext(
                OWNER.toString(), WS.toString(), childId.toString(), childRun.toString(),
                toolCall.toString(), "read_file"));
        assertThrows(IllegalArgumentException.class, () -> resolver.validateAgentInvocationContext(
                OWNER.toString(), WS.toString(), childId.toString(), childRun.toString(),
                toolCall.toString(), "delete_file"));
    }
    @Test
    void toolBoundaryStillFailsClosedWhenTheCrossPrincipalChainIsBroken() {
        UUID ghostRoot = UUID.randomUUID();
        UUID childId = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID parentRun = UUID.randomUUID();
        UUID childRun = UUID.randomUUID();
        UUID toolCall = UUID.randomUUID();
        Map<UUID, SessionReadService.SessionPathView> sessions = Map.of(
                childId, node(childId, OWNER, WS, p2, ghostRoot, parentRun, Session.KIND_SPAWN));
        Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs = Map.of(
                childRun, run(childRun, childId));
        McpInvocationService mcpInvocationService = mock(McpInvocationService.class);
        when(mcpInvocationService.findAgentInvocationContext(childRun.toString(), toolCall.toString()))
                .thenReturn(Optional.of(new McpInvocationService.InvocationContextView("active",
                        childId.toString(), OWNER.toString(), WS.toString(), childRun.toString(),
                        "read_file")));
        GrantPrincipalPathResolver resolver = new GrantPrincipalPathResolver(
                mockSessionReadService(sessions), mockChatRunReadService(runs), mcpInvocationService);
        assertThrows(IllegalArgumentException.class, () -> resolver.validateAgentInvocationContext(
                OWNER.toString(), WS.toString(), childId.toString(), childRun.toString(),
                toolCall.toString(), "read_file"));
    }
    private static SessionReadService mockSessionReadService(
            Map<UUID, SessionReadService.SessionPathView> sessions) {
        SessionReadService service = mock(SessionReadService.class);
        when(service.findById(any()))
                .thenAnswer(call -> Optional.ofNullable(sessions.get(call.<UUID>getArgument(0))));
        return service;
    }
    private static ChatRunStatusReadService mockChatRunReadService(
            Map<UUID, ChatRunStatusReadService.ChatRunStatusView> runs) {
        ChatRunStatusReadService service = mock(ChatRunStatusReadService.class);
        when(service.findById(any()))
                .thenAnswer(call -> Optional.ofNullable(runs.get(call.<UUID>getArgument(0))));
        return service;
    }
}
