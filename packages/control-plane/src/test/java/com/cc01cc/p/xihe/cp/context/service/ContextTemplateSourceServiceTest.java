package com.cc01cc.p.xihe.cp.context.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentMemoryInjectionService;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.AgentActingUserContextResolver;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEffect;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.PolicyVerdict;
import com.cc01cc.p.xihe.cp.policy.PolicyLayer;
import com.cc01cc.p.xihe.cp.runtime.RuntimeContextSourceClient;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.skill.SkillCatalogSnapshotService;
import com.cc01cc.p.xihe.cp.skill.SkillCatalogSourceService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ContextTemplateSourceServiceTest {
    private static final String USER = UUID.randomUUID().toString();
    private static final String WORKSPACE = UUID.randomUUID().toString();
    private static final String SESSION_ID = UUID.randomUUID().toString();
    private static final String RUN_ID = UUID.randomUUID().toString();
    private final RuntimeContextSourceClient runtime = mock(RuntimeContextSourceClient.class);
    private final PolicyEngine policy = mock(PolicyEngine.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final AgentMemoryInjectionService memoryInjection = mock(AgentMemoryInjectionService.class);
    private final AgentActingUserContextResolver actingUsers = mock(AgentActingUserContextResolver.class);
    private final AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
    /** PLAN-0628: only the delegation is asserted here; the listing logic has its own test. */
    private final SkillCatalogSourceService skillCatalog = mock(SkillCatalogSourceService.class);

    @Test
    void listsOnlySafeFilteredPathsAndNeverFollowsSymlinks() throws Exception {
        allowPolicy();
        when(runtime.listDirectory(WORKSPACE, ".")).thenReturn(ready(
                entry("src", "src", true, false), entry("link", "link", true, true),
                entry("README.md", "README.md", false, false), entry("secret", "secret", false, false)));
        when(runtime.listDirectory(WORKSPACE, "src")).thenReturn(ready(
                entry("AGENTS.md", "src/AGENTS.md", false, false), entry("nested", "src/nested", true, false)));
        when(runtime.listDirectory(WORKSPACE, "src/nested")).thenReturn(ready(
                entry("a.txt", "src/nested/a.txt", false, false)));

        Map<String, Object> result = resolve("workspace_tree", "{\"root\":\"session_workspace\","
                + "\"maxDepth\":2,\"includeFiles\":true,\"maxEntries\":10,"
                + "\"excludePatterns\":[\"SECRET\"]}");
        assertEquals("ready", result.get("status"));
        assertEquals(List.of("src/", "README.md", "src/AGENTS.md", "src/nested/", "src/nested/a.txt"), result.get("items"));
        verify(runtime, never()).listDirectory(WORKSPACE, "link");
    }

    @Test
    void agentsTreeReturnsOnlyConfiguredFilePathsAndBoundsDepthAndEntries() throws Exception {
        allowPolicy();
        when(runtime.listDirectory(WORKSPACE, ".")).thenReturn(ready(
                entry("AGENTS.md", "AGENTS.md", false, false), entry("deep", "deep", true, false),
                entry("other.md", "other.md", false, false)));
        when(runtime.listDirectory(WORKSPACE, "deep")).thenReturn(ready(
                entry("agents.md", "deep/agents.md", false, false), entry("child", "deep/child", true, false)));
        Map<String, Object> result = resolve("agents_md_tree", "{\"root\":\"session_workspace\","
                + "\"maxDepth\":1,\"maxEntries\":1,\"fileNames\":[\"AGENTS.md\"]}");
        assertEquals(List.of("AGENTS.md"), result.get("items"));
        assertTrue((Boolean) result.get("truncated"));
        verify(runtime, never()).listDirectory(WORKSPACE, "deep/child");
    }

    @Test
    void askDenyAndRuntimeErrorsAreExplicitAndDoNotBecomeEmptySuccess() throws Exception {
        when(policy.loadContext(USER, WORKSPACE, SESSION_ID)).thenReturn(PolicyContext.EMPTY);
        when(policy.allowsByGrant(any(), eq("list_directory"), anyString(), eq(SESSION_ID),
                eq(USER), eq(WORKSPACE), eq(false))).thenReturn(true);
        when(policy.evaluateVerdict(any(), eq("list_directory"), anyString(), eq(SESSION_ID),
                isNull(), eq(USER), eq(WORKSPACE))).thenReturn(
                PolicyVerdict.of(PolicyEffect.ASK, null, PolicyLayer.BUILTIN, "manual", "approval"));
        Map<String, Object> asked = resolve("workspace_tree", standardConfig());
        assertEquals("approval_required", asked.get("status"));
        verifyNoInteractions(runtime);

        when(policy.evaluateVerdict(any(), anyString(), anyString(), anyString(), any(), anyString(), anyString()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, null, PolicyLayer.BUILTIN, "auto", "allowed"));
        when(runtime.listDirectory(WORKSPACE, "."))
                .thenReturn(new RuntimeContextSourceClient.DirectoryRead(List.of(), "failed", 403));
        Map<String, Object> failed = resolve("workspace_tree", standardConfig());
        assertEquals("failed", failed.get("status"));
        assertNotEquals("ready", failed.get("status"));
        assertEquals(List.of(), failed.get("items"));

        when(runtime.listDirectory(WORKSPACE, "."))
                .thenReturn(new RuntimeContextSourceClient.DirectoryRead(List.of(), "unavailable", null));
        Map<String, Object> unavailable = resolve("workspace_tree", standardConfig());
        assertEquals("unavailable", unavailable.get("status"));
        assertEquals(List.of(), unavailable.get("items"));

        when(policy.evaluateVerdict(any(), anyString(), anyString(), anyString(), any(), anyString(), anyString()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.DENY, null, PolicyLayer.BUILTIN, "manual", "denied"));
        Map<String, Object> denied = resolve("workspace_tree", standardConfig());
        assertEquals("failed", denied.get("status"));
        assertEquals("policy_denied", ((List<?>) denied.get("diagnostics")).getFirst());
    }

    @Test
    void grantDeniedStopsBeforePolicyVerdictAndRuntime() throws Exception {
        when(policy.loadContext(USER, WORKSPACE, SESSION_ID)).thenReturn(PolicyContext.EMPTY);
        when(policy.allowsByGrant(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(false);
        Map<String, Object> result = resolve("workspace_tree", standardConfig());
        assertEquals("failed", result.get("status"));
        verify(policy, never()).evaluateVerdict(any(), anyString(), anyString(), anyString(), any(), anyString(), anyString());
        verifyNoInteractions(runtime);
    }

    @Test
    void allTreeComponentsShareOnePerRunRuntimeRequestBudget() throws Exception {
        allowPolicy();
        RuntimeContextSourceClient.DirectoryEntry[] rootEntries = new RuntimeContextSourceClient.DirectoryEntry[600];
        for (int index = 0; index < rootEntries.length; index++) {
            String name = "dir-" + index;
            rootEntries[index] = entry(name, name, true, false);
        }
        when(runtime.listDirectory(WORKSPACE, ".")).thenReturn(ready(rootEntries));
        when(runtime.listDirectory(eq(WORKSPACE), argThat(path -> path != null && path.startsWith("dir-"))))
                .thenReturn(ready());

        String firstId = "11111111-1111-4111-8111-111111111111";
        String secondId = "22222222-2222-4222-8222-222222222222";
        String snapshot = "{\"template\":{\"components\":["
                + "{\"instanceId\":\"" + firstId + "\",\"type\":\"workspace_tree\",\"enabled\":true,"
                + "\"config\":{\"root\":\"session_workspace\",\"maxDepth\":2,\"includeFiles\":true,\"maxEntries\":2000}},"
                + "{\"instanceId\":\"" + secondId + "\",\"type\":\"workspace_tree\",\"enabled\":true,"
                + "\"config\":{\"root\":\"session_workspace\",\"maxDepth\":2,\"includeFiles\":true,\"maxEntries\":2000}}]}}";
        ContextTemplateSourceService.RunContext run = new ContextTemplateSourceService.RunContext(
                RUN_ID, SESSION_ID, WORKSPACE, USER, mapper.readTree(snapshot), null, null);
        Session session = new Session(WORKSPACE, USER, "bounded tree");
        session.setId(UUID.fromString(SESSION_ID));

        Map<String, Object> sources = new ContextTemplateSourceService(runtime, policy, mapper,
                memoryInjection, skillCatalog, actingUsers, principals).resolve(run, session);

        assertEquals(2, sources.size());
        assertEquals("truncated", ((Map<?, ?>) sources.get(firstId)).get("status"));
        assertEquals("truncated", ((Map<?, ?>) sources.get(secondId)).get("status"));
        verify(runtime, times(512)).listDirectory(eq(WORKSPACE), anyString());
    }

    /**
     * PLAN-0678 V4：**没有 components 时必须说 `no_components`，不能静默**。
     * 迁移期会话（D-215 不迁移）的 `context_template_snapshot` 没有 components 数组，
     * 旧行为是"返回空 map 就完事"—— 排查时看起来像"记忆没生效"而不是"快照缺清单"。
     */
    @Test
    void noComponentsSnapshotLogsTheDiagnosticInsteadOfStayingSilent() throws Exception {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
                .getLogger(ContextTemplateSourceService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ContextTemplateSourceService.RunContext run = new ContextTemplateSourceService.RunContext(
                    RUN_ID, SESSION_ID, WORKSPACE, USER,
                    mapper.readTree("{\"template\":{\"document\":\"{{component:x}}\"}}"), null, USER);
            Session session = new Session(WORKSPACE, USER, "no components");
            session.setId(UUID.fromString(SESSION_ID));

            Map<String, Object> sources = new ContextTemplateSourceService(runtime, policy, mapper,
                    memoryInjection, skillCatalog, actingUsers, principals).resolve(run, session);

            assertTrue(sources.isEmpty(), "no manifest means no injected source: " + sources);
            assertTrue(appender.list.stream()
                            .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                            .anyMatch(message -> message.contains(ContextTemplateSourceService.DIAGNOSTIC_NO_COMPONENTS)),
                    "PLAN-0678 V4: a missing component manifest must say `no_components`");
        } finally {
            logger.detachAppender(appender);
        }
    }
    @Test
    void agentMemoryComponentResolvesForTheRunPrincipal() throws Exception {
        // BL-284: once the admission snapshot carries the context template's components, the memory
        // component must resolve with the RUN's principal (not the session owner) and echo the
        // snapshot CP built — this is the CP half of "memory reaches outbound".
        Map<String, Object> snapshot = Map.of(
                "status", "ready",
                "entries", List.of(Map.of("content", "remembered fact")),
                "truncated", false,
                "diagnostics", List.of());
        when(memoryInjection.snapshot(any(), any(), anyString(), any(), any(), anyInt(), anyInt()))
                .thenReturn(snapshot);
        when(principals.findById(UUID.fromString(USER)))
                .thenReturn(Optional.of(principalWithPartition(AgentPrincipal.DATA_PARTITION_PRINCIPAL)));

        String componentSnapshot = "{\"template\":{\"components\":[{\"instanceId\":\"memory-1\","
                + "\"type\":\"agent_memory\",\"enabled\":true,\"config\":{\"maxEntries\":24,\"maxTokens\":4000}}]}}";
        ContextTemplateSourceService.RunContext run = new ContextTemplateSourceService.RunContext(
                RUN_ID, SESSION_ID, WORKSPACE, USER, mapper.readTree(componentSnapshot), null, USER);
        Session session = new Session(WORKSPACE, USER, "memory test");
        session.setId(UUID.fromString(SESSION_ID));

        Map<String, Object> sources = new ContextTemplateSourceService(runtime, policy, mapper,
                memoryInjection, skillCatalog, actingUsers, principals).resolve(run, session);

        assertEquals(snapshot, sources.get("memory-1"));
        verify(memoryInjection).snapshot(UUID.fromString(USER), UUID.fromString(WORKSPACE),
                RUN_ID, UUID.fromString(USER), null, 24, 4000);
    }

    @Test
    void actingUserContextFromAnotherRunNeverReachesThisRunsMemorySnapshot() throws Exception {
        Map<String, Object> snapshot = Map.of(
                "status", "ready",
                "entries", List.of(Map.of("content", "agent-only")),
                "truncated", false,
                "diagnostics", List.of());
        when(memoryInjection.snapshot(any(), any(), anyString(), any(), isNull(), anyInt(), anyInt()))
                .thenReturn(snapshot);
        when(principals.findById(UUID.fromString(USER)))
                .thenReturn(Optional.of(principalWithPartition(AgentPrincipal.DATA_PARTITION_ACTING_USER)));
        when(actingUsers.resolveForPrincipal(UUID.fromString(USER)))
                .thenReturn(Optional.of(new AgentActingUserContextResolver.ActingUserContext(
                        UUID.fromString(USER), UUID.fromString(USER), UUID.fromString(SESSION_ID),
                        UUID.randomUUID(), UUID.fromString(WORKSPACE))));

        String componentSnapshot = "{\"template\":{\"components\":[{\"instanceId\":\"memory-1\","
                + "\"type\":\"agent_memory\",\"enabled\":true,\"config\":{\"maxEntries\":24,"
                + "\"maxTokens\":4000}}]}}";
        ContextTemplateSourceService.RunContext run = new ContextTemplateSourceService.RunContext(
                RUN_ID, SESSION_ID, WORKSPACE, USER, mapper.readTree(componentSnapshot), null, USER);
        Session session = new Session(WORKSPACE, USER, "memory privacy test");
        session.setId(UUID.fromString(SESSION_ID));

        Map<String, Object> sources = new ContextTemplateSourceService(runtime, policy, mapper,
                memoryInjection, skillCatalog, actingUsers, principals).resolve(run, session);

        assertEquals(snapshot, sources.get("memory-1"));
        verify(memoryInjection).snapshot(UUID.fromString(USER), UUID.fromString(WORKSPACE),
                RUN_ID, UUID.fromString(USER), null, 24, 4000);
    }

    @Test
    void matchingActingUserContextIsPassedIntoTheMemorySnapshot() throws Exception {
        Map<String, Object> snapshot = Map.of(
                "status", "ready",
                "entries", List.of(Map.of("content", "agent and user memory")),
                "truncated", false,
                "diagnostics", List.of());
        when(memoryInjection.snapshot(any(), any(), anyString(), any(), eq(UUID.fromString(USER)),
                anyInt(), anyInt())).thenReturn(snapshot);
        when(principals.findById(UUID.fromString(USER)))
                .thenReturn(Optional.of(principalWithPartition(AgentPrincipal.DATA_PARTITION_ACTING_USER)));
        when(actingUsers.resolveForPrincipal(UUID.fromString(USER)))
                .thenReturn(Optional.of(new AgentActingUserContextResolver.ActingUserContext(
                        UUID.fromString(USER), UUID.fromString(USER), UUID.fromString(SESSION_ID),
                        UUID.fromString(RUN_ID), UUID.fromString(WORKSPACE))));

        String componentSnapshot = "{\"template\":{\"components\":[{\"instanceId\":\"memory-1\","
                + "\"type\":\"agent_memory\",\"enabled\":true,\"config\":{\"maxEntries\":24,"
                + "\"maxTokens\":4000}}]}}";
        ContextTemplateSourceService.RunContext run = new ContextTemplateSourceService.RunContext(
                RUN_ID, SESSION_ID, WORKSPACE, USER, mapper.readTree(componentSnapshot), null, USER);
        Session session = new Session(WORKSPACE, USER, "memory acting-user test");
        session.setId(UUID.fromString(SESSION_ID));

        Map<String, Object> sources = new ContextTemplateSourceService(runtime, policy, mapper,
                memoryInjection, skillCatalog, actingUsers, principals).resolve(run, session);

        assertEquals(snapshot, sources.get("memory-1"));
        verify(memoryInjection).snapshot(UUID.fromString(USER), UUID.fromString(WORKSPACE),
                RUN_ID, UUID.fromString(USER), UUID.fromString(USER), 24, 4000);
    }

    @Test
    void skillCatalogComponentDelegatesWithACountBoundAndEchoesTheView() throws Exception {
        SkillCatalogSourceService.ComponentView view = new SkillCatalogSourceService.ComponentView(
                SkillCatalogSourceService.STATUS_READY, SkillCatalogSourceService.SOURCE,
                List.of("alpha — a"), false, List.of());
        when(skillCatalog.resolve(any())).thenReturn(view);

        Map<String, Object> source = resolve("skill_catalog",
                "{\"maxSkills\":7,\"includeDescriptions\":false,\"sort\":\"binding\"}");

        assertEquals(SkillCatalogSourceService.SOURCE, source.get("source"));
        assertEquals(List.of("alpha — a"), source.get("items"));
        ArgumentCaptor<SkillCatalogSourceService.Request> captor =
                ArgumentCaptor.forClass(SkillCatalogSourceService.Request.class);
        verify(skillCatalog).resolve(captor.capture());
        // CP hands over a COUNT; it must never hand over a token budget (that is the Agent's budget pool).
        assertEquals(7, captor.getValue().maxSkills());
        assertTrue(!captor.getValue().includeDescriptions());
        assertEquals(SkillCatalogSourceService.SORT_BINDING, captor.getValue().sort());
        assertEquals(UUID.fromString(USER), captor.getValue().userId());
        assertEquals(UUID.fromString(WORKSPACE), captor.getValue().workspaceId());
    }

    /**
     * D28-39, asserted the strong way: with a snapshot present the live resolver is <b>never</b>
     * called. "The row did not change" would be too weak — the invariant is about the rendered block.
     */
    @Test
    void aFrozenSnapshotIsTheOnlyReadSourceAndLiveBindingsAreNeverConsulted() throws Exception {
        String frozenSkillId = UUID.randomUUID().toString();
        JsonNode frozen = mapper.readTree("{\"status\":\"ready\",\"source\":\"skill_bindings\","
                + "\"maxSkills\":40,\"snapshotSource\":\"frozen\",\"truncated\":false,"
                + "\"diagnostics\":[],\"items\":[{\"skillId\":" + "\"" + frozenSkillId + "\","
                + "\"qualifiedName\":\"user:instance:instance:alpha\",\"name\":\"alpha\","
                + "\"description\":\"from the snapshot\",\"version\":3,\"contentHash\":\"h\","
                + "\"oversize\":false,\"tier\":{\"subjectType\":\"user\",\"scopeType\":\"instance\","
                + "\"definitionScopeType\":\"instance\"}}]}");

        Map<String, Object> source = resolve("skill_catalog",
                "{\"maxSkills\":40,\"includeDescriptions\":true,\"sort\":\"binding\"}", frozen);

        // D-1277 (F-11): the rendered row ends with the [skillId=...] token (skill_read is
        // uuid-only); the SUFFIX keeps the agent budget pool's dedupe key (text before " — ") intact.
        assertEquals(List.of("alpha — from the snapshot [skillId=" + frozenSkillId + "]"),
                source.get("items"));
        assertEquals("ready", source.get("status"));
        assertEquals(SkillCatalogSourceService.SOURCE, source.get("source"));
        verifyNoInteractions(skillCatalog);
    }

    /** D28-40: a pre-M2a Run still resolves live, but the view and the log must say it did. */
    @Test
    void aLegacyRunWithoutASnapshotFallsBackToLiveAndSaysSo() throws Exception {
        when(skillCatalog.resolve(any())).thenReturn(new SkillCatalogSourceService.ComponentView(
                SkillCatalogSourceService.STATUS_READY, SkillCatalogSourceService.SOURCE,
                List.of("alpha — live"), false, List.of()));

        Map<String, Object> source = resolve("skill_catalog",
                "{\"maxSkills\":40,\"includeDescriptions\":true,\"sort\":\"binding\"}",
                mapper.createObjectNode());

        assertEquals(List.of("alpha — live"), source.get("items"));
        assertTrue(((List<?>) source.get("diagnostics"))
                .contains(SkillCatalogSnapshotService.DIAG_ABSENT), "fallback must be visible");
        verify(skillCatalog).resolve(any());
    }

    /**
     * A CP-side cut (maxSkills) happens before the Agent's budget sees the listing, so the flag has to
     * survive the snapshot path — otherwise the model reads a partial listing as the complete set.
     */
    @Test
    void aTruncatedSnapshotKeepsTheFlagTheAgentAnnounces() throws Exception {
        JsonNode frozen = mapper.readTree("{\"status\":\"truncated\",\"source\":\"skill_bindings\","
                + "\"maxSkills\":1,\"truncated\":true,"
                + "\"diagnostics\":[\"skill_catalog_max_skills_reached\"],\"items\":[{\"name\":\"alpha\","
                + "\"qualifiedName\":\"user:instance:instance:alpha\",\"description\":\"d\"}]}");

        Map<String, Object> source = resolve("skill_catalog",
                "{\"maxSkills\":1,\"includeDescriptions\":true,\"sort\":\"binding\"}", frozen);

        assertEquals("truncated", source.get("status"));
        assertEquals(Boolean.TRUE, source.get("truncated"));
        assertEquals(List.of("alpha — d"), source.get("items"));
        verifyNoInteractions(skillCatalog);
    }

    private Map<String, Object> resolve(String type, String config) throws Exception {
        return resolve(type, config, null);
    }

    private Map<String, Object> resolve(String type, String config, JsonNode skillsSnapshot) throws Exception {
        String snapshot = "{\"template\":{\"components\":[{\"instanceId\":\"component-1\","
                + "\"type\":\"" + type + "\",\"enabled\":true,\"config\":" + config + "}]}}";
        ContextTemplateSourceService.RunContext run = new ContextTemplateSourceService.RunContext(
                RUN_ID, SESSION_ID, WORKSPACE, USER, mapper.readTree(snapshot), skillsSnapshot, null);
        Session session = new Session(WORKSPACE, USER, "tree test");
        session.setId(UUID.fromString(SESSION_ID));
        return (Map<String, Object>) new ContextTemplateSourceService(runtime, policy, mapper,
                memoryInjection, skillCatalog, actingUsers, principals)
                .resolve(run, session).get("component-1");
    }

    private static AgentPrincipal principalWithPartition(String partition) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setDataPartition(partition);
        principal.setAgentOwnerUserId(UUID.fromString(USER));
        principal.setName("test principal");
        return principal;
    }

    private void allowPolicy() {
        when(policy.loadContext(USER, WORKSPACE, SESSION_ID)).thenReturn(PolicyContext.EMPTY);
        when(policy.allowsByGrant(any(), eq("list_directory"), anyString(), eq(SESSION_ID),
                eq(USER), eq(WORKSPACE), eq(false))).thenReturn(true);
        when(policy.evaluateVerdict(any(), eq("list_directory"), anyString(), eq(SESSION_ID),
                isNull(), eq(USER), eq(WORKSPACE))).thenReturn(
                PolicyVerdict.of(PolicyEffect.ALLOW, null, PolicyLayer.BUILTIN, "auto", "allowed"));
    }

    private static RuntimeContextSourceClient.DirectoryRead ready(RuntimeContextSourceClient.DirectoryEntry... entries) {
        return new RuntimeContextSourceClient.DirectoryRead(List.of(entries), "ready", 200);
    }

    private static RuntimeContextSourceClient.DirectoryEntry entry(String name, String path, boolean dir, boolean symlink) {
        return new RuntimeContextSourceClient.DirectoryEntry(name, path, dir, symlink);
    }

    private static String standardConfig() {
        return "{\"root\":\"session_workspace\",\"maxDepth\":2,\"includeFiles\":true,\"maxEntries\":10}";
    }
}
