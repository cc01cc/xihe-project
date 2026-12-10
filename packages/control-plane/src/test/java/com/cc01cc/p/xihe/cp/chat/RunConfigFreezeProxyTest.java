package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.proxy.ProxyExitKind;
import com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionGrantContinuationService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspacePermissionRootsService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** D-2019: a continuation Run inherits its parent's frozen proxy instead of resolving again. */
class RunConfigFreezeProxyTest {

    @Test
    void continuationCopiesTheParentFreezeInsteadOfReResolvingTheConnection() {
        ChatRunRepository runs = mock(ChatRunRepository.class);
        ProxyPolicyService proxyPolicies = mock(ProxyPolicyService.class);
        SessionGrantContinuationService continuationGrants =
                mock(SessionGrantContinuationService.class);
        RunConfigFreeze freeze = new RunConfigFreeze(
                mock(WorkspaceAgentRepository.class),
                mock(SessionParticipantRepository.class),
                mock(GrantPrincipalPathResolver.class),
                mock(WorkspacePermissionRootsService.class),
                new ObjectMapper());
        ReflectionTestUtils.setField(freeze, "chatRuns", runs);
        ReflectionTestUtils.setField(freeze, "proxyPolicies", proxyPolicies);
        ReflectionTestUtils.setField(freeze, "sessionGrants", continuationGrants);

        UUID parentRunId = UUID.randomUUID();
        UUID childRunId = UUID.randomUUID();
        String userId = UUID.randomUUID().toString();
        String workspaceId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        ChatRun child = new ChatRun(childRunId.toString(), sessionId, userId, workspaceId,
                "idem", "hash", "provider", "model", "none", "accepted");
        child.setProviderConnectionId(UUID.randomUUID().toString());
        when(runs.findById(childRunId)).thenReturn(Optional.of(child));
        when(proxyPolicies.frozenRun(childRunId, ProxyExitKind.PROVIDER_CONNECTION))
                .thenReturn(Optional.empty());
        when(proxyPolicies.inheritRunFreeze(userId, childRunId, parentRunId,
                UUID.fromString(workspaceId), ProxyExitKind.PROVIDER_CONNECTION))
                .thenReturn(new ProxyPolicyService.FreezeView(childRunId.toString(),
                        "provider_connection", "direct", 7L, null));

        freeze.freezeContinuationProxy(new ContinuationRunDispatchRequestedEvent(
                parentRunId.toString(), childRunId.toString(), List.of()));

        verify(proxyPolicies).inheritRunFreeze(userId, childRunId, parentRunId,
                UUID.fromString(workspaceId), ProxyExitKind.PROVIDER_CONNECTION);
        verify(continuationGrants).inheritForRun(
                childRunId.toString(), parentRunId.toString());
        verify(proxyPolicies, never()).freezeProviderConnectionRun(
                userId, childRunId, UUID.fromString(workspaceId),
                UUID.fromString(sessionId), null);
    }
}
