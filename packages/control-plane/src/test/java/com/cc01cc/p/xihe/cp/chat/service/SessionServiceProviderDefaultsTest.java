package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspacelessDefaultRoster;

import com.cc01cc.p.xihe.cp.chat.SessionProviderDefaults;
import com.cc01cc.p.xihe.cp.chat.WorkspaceSessionDefaultRoster;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.SessionPolicyState;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionBranchRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionForkRequestRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.UUID;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 2026-11-04 P0（task-24）：{@code SessionService.createAgentSession} 的默认绑定行为。
 *
 * <p>四个契约：①三件套全空 + 有默认 ⇒ 补齐 connection/model/template 且 revision 快照正确；
 * ②显式传值优先（不查默认、不被覆盖）；③解析不到默认 ⇒ 仍可创建未绑定会话；
 * ④显式 provider/model 但不给 connection ⇒ 仍可创建未绑定会话，连接留给目标 Agent 发送时解析。</p>
 */
@ExtendWith(MockitoExtension.class)
class SessionServiceProviderDefaultsTest {

    private static final String USER = "11111111-1111-4111-8111-111111111111";
    private static final String WORKSPACE = "22222222-2222-4222-8222-222222222222";
    private static final String PRINCIPAL = "33333333-3333-4333-8333-333333333333";
    private static final String TEMPLATE_ID = "55555555-5555-4555-8555-555555555555";

    @Mock private SessionRepository sessionRepository;
    @Mock private SessionForkRequestRepository forkRequestRepository;
    @Mock private SessionBranchRepository sessionBranchRepository;
    @Mock private MessageRepository messageRepository;
    @Mock private WorkspaceService workspaceService;
    @Mock private ChatAttachmentService chatAttachmentService;
    @Mock private ProviderConnectionService providerConnectionService;
    @Mock private SessionPolicyState sessionPolicyState;
    @Mock private DbLockTimeout dbLockTimeout;
    @Mock private AgentPrincipalService agentPrincipalService;
    @Mock private EntityManager entityManager;
    @Mock private ContextService contextService;
    @Mock private McpInvocationService mcpInvocationService;
    @Mock private GrantDefaultService grantDefaultService;
    @Mock private WorkspaceBackendPolicy backendPolicy;
    @Mock private SessionParticipantService sessionParticipantService;
    @Mock private SessionReadAccess sessionReadAccess;
    @Mock private WorkspacelessDefaultRoster workspacelessDefaultRoster;
    @Mock private WorkspaceSessionDefaultRoster workspaceSessionDefaultRoster;
    @Mock private ApiRequestTemplateService apiRequestTemplates;
    @Mock private SessionProviderDefaults sessionProviderDefaults;
    @Mock private SessionConfigSnapshotService sessionConfigSnapshotService;
    @Mock private MultiuserUsageService multiuserUsage;

    @InjectMocks private SessionService sessionService;

    @org.junit.jupiter.api.BeforeEach
    void injectFieldDependencies() {
        // SessionService 有两个 @Autowired 字段（模板服务与默认值解析器），构造器注入覆盖不到。
        ReflectionTestUtils.setField(sessionService, "apiRequestTemplates", apiRequestTemplates);
        ReflectionTestUtils.setField(sessionService, "sessionProviderDefaults", sessionProviderDefaults);
        ReflectionTestUtils.setField(sessionService, "sessionConfigSnapshotService",
                sessionConfigSnapshotService);
    }

    private static ProviderConnection connection(String provider, long revision) {
        ProviderConnection connection = mock(ProviderConnection.class);
        when(connection.getProviderId()).thenReturn(provider);
        when(connection.getRevision()).thenReturn(revision);
        when(connection.getId()).thenReturn(UUID.randomUUID());
        return connection;
    }

    private void stubCapAndSave() {
        // task-1373: create no longer resolves a cap payload (the per-Session column is gone, V193); the
        // D-49 gate it carried is now requireActiveWorkspaceBinding, a void call on the mock.
        when(sessionRepository.save(any(Session.class))).thenAnswer(invocation -> invocation.getArgument(0));
    }

    private void stubTemplateSnapshot(ProviderConnection connection, String model) {
        ObjectNode snapshot = JsonNodeFactory.instance.objectNode();
        snapshot.put("layer", "instance");
        snapshot.put("templateId", TEMPLATE_ID);
        snapshot.put("version", 3);
        when(apiRequestTemplates.resolve(any(), eq(model), any(), any(), any()))
                .thenReturn(snapshot);
    }

    @Test
    void defaultsFillBindingAndTemplateSnapshot() {
        stubCapAndSave();
        ProviderConnection bound = connection("deepseek", 7L);
        when(sessionProviderDefaults.resolveOrNull(USER, WORKSPACE, PRINCIPAL))
                .thenReturn(new SessionProviderDefaults.Defaults("deepseek", "deepseek-flash",
                        "conn-1", "llm-profile"));
        when(apiRequestTemplates.lockConnection("conn-1")).thenReturn(bound);
        when(providerConnectionService.requireUsableForOwner(anyString(), anyString(), anyString()))
                .thenReturn(bound);
        stubTemplateSnapshot(bound, "deepseek-flash");

        Session session = sessionService.createAgentSession(USER, WORKSPACE, "t",
                null, null, null, PRINCIPAL);

        assertEquals(bound.getId().toString(), session.getProviderConnectionId(),
                "落库的是连接行的规范化 id（不是请求里的任意字符串）");
        assertEquals(7L, session.getConnectionRevision(), "revision 快照必须与连接一致");
        assertEquals("deepseek", session.getModelProvider());
        assertEquals("deepseek-flash", session.getModelName());
        assertEquals("instance", session.getContextTemplateLayer());
        assertEquals(UUID.fromString(TEMPLATE_ID), session.getContextTemplateId());
        assertEquals(3, session.getContextTemplateVersion());
        // task-1373: the D-49 fail-closed gate that used to ride on resolveCapFor stays explicit.
        verify(agentPrincipalService).requireActiveWorkspaceBinding(PRINCIPAL, WORKSPACE);
    }

    @Test
    void explicitValuesAreNeverOverridden() {
        stubCapAndSave();
        ProviderConnection explicit = connection("openai", 2L);
        when(apiRequestTemplates.lockConnection("conn-explicit")).thenReturn(explicit);
        when(providerConnectionService.requireUsableForOwner(anyString(), anyString(), anyString()))
                .thenReturn(explicit);
        stubTemplateSnapshot(explicit, "gpt-5.1");

        Session session = sessionService.createAgentSession(USER, WORKSPACE, "t",
                "openai", "gpt-5.1", "conn-explicit", PRINCIPAL);

        verify(sessionProviderDefaults, never()).resolveOrNull(any(), any(), any());
        assertEquals(explicit.getId().toString(), session.getProviderConnectionId());
        assertEquals(2L, session.getConnectionRevision());
        assertEquals("openai", session.getModelProvider());
        assertEquals("gpt-5.1", session.getModelName());
    }

    @Test
    void missingDefaultsCreatesAnUnboundSession() {
        stubCapAndSave();
        when(sessionProviderDefaults.resolveOrNull(USER, WORKSPACE, PRINCIPAL)).thenReturn(null);

        Session session = sessionService.createAgentSession(USER, WORKSPACE, "t",
                null, null, null, PRINCIPAL);

        assertNull(session.getProviderConnectionId());
        assertNull(session.getConnectionRevision());
        assertNull(session.getModelProvider());
        assertNull(session.getModelName());
        assertNull(session.getContextTemplateLayer());
        verify(apiRequestTemplates, never()).effectiveConnections(anyString(), anyString(), anyString());
        verify(sessionRepository).save(session);
    }

    @Test
    void noExplicitAgentCreatesUnboundSessionAndSeedsWorkspaceRoster() {
        stubCapAndSave();
        Session session = sessionService.createAgentSession(USER, WORKSPACE, "t",
                null, null, null, null);
        assertNull(session.getProviderConnectionId());
        verify(workspaceSessionDefaultRoster).seed(session, USER);
        verify(sessionProviderDefaults, never()).resolveOrNull(any(), any(), any());
        verify(sessionParticipantService).ensureDefaultToParticipant(session.getId(), null);
    }

    @Test
    void explicitProviderWithoutConnectionCreatesAnUnboundSession() {
        stubCapAndSave();
        when(providerConnectionService.listVisibleEntities()).thenReturn(List.of());

        Session session = sessionService.createAgentSession(USER, WORKSPACE, "t",
                "deepseek", "deepseek-flash", null, PRINCIPAL);

        assertNull(session.getProviderConnectionId());
        assertNull(session.getModelProvider(),
                "provider/model without a connection is a partial bundle; it is not a Session binding");
        assertNull(session.getModelName());
        verify(apiRequestTemplates, never()).effectiveConnections(anyString(), anyString(), anyString());
        verify(sessionRepository).save(session);
    }

    @Test
    void unboundProviderPinsTheTemplateFromAnUnverifiedVisibleConnection() {
        stubCapAndSave();
        ProviderConnection notReady = mock(ProviderConnection.class);
        when(notReady.getId()).thenReturn(UUID.randomUUID());
        when(notReady.getProviderId()).thenReturn("deepseek");
        when(notReady.isEnabled()).thenReturn(true);
        when(notReady.getOwnerType()).thenReturn(ProviderConnection.OWNER_USER);
        when(notReady.getOwnerId()).thenReturn(USER);
        when(notReady.getApiTypeId()).thenReturn("openai-chat-completions");
        when(notReady.getApiTypeVersion()).thenReturn(1);
        when(providerConnectionService.listVisibleEntities()).thenReturn(List.of(notReady));
        stubTemplateSnapshot(notReady, "deepseek-flash");

        Session session = sessionService.createAgentSession(USER, WORKSPACE, "t",
                "deepseek", "deepseek-flash", null, PRINCIPAL);

        assertNull(session.getProviderConnectionId(),
                "an UNVERIFIED connection is never written as a model binding");
        assertEquals("instance", session.getContextTemplateLayer());
        assertEquals(UUID.fromString(TEMPLATE_ID), session.getContextTemplateId());
        assertEquals(3, session.getContextTemplateVersion());
    }

    @Test
    void deferredDefaultConfigurationStillCreatesTheSession() {
        stubCapAndSave();
        when(sessionProviderDefaults.resolveOrNull(USER, WORKSPACE, PRINCIPAL))
                .thenThrow(new CpApiException(HttpStatus.CONFLICT, "LLM_PROFILE_CONFLICT",
                        "No usable provider connection matches the profile"));

        Session session = sessionService.createAgentSession(USER, WORKSPACE, "t",
                null, null, null, PRINCIPAL);

        assertNull(session.getProviderConnectionId());
        assertNull(session.getModelProvider());
        assertNull(session.getModelName());
        verify(sessionRepository).save(session);
    }
}
