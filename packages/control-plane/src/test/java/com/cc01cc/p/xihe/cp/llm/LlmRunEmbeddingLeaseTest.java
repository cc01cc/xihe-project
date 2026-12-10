package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.chat.LlmDispatchBindingAdapter;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderCredentialLease;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialAccess;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseService;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderCredentialLeaseRepository;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmRunEmbeddingLeaseTest {
    private final UUID runId = UUID.randomUUID();
    private final String user = UUID.randomUUID().toString();
    private final String workspace = UUID.randomUUID().toString();
    private final String connectionId = UUID.randomUUID().toString();
    private final ProviderCredentialLease lease = new ProviderCredentialLease();
    private final ProviderCredentialLeaseService leases = mock(ProviderCredentialLeaseService.class);
    private final LlmDispatchResolver resolver;
    private final LlmDispatchRequest request;

    LlmRunEmbeddingLeaseTest() {
        lease.setRunId(runId.toString());
        lease.setUserId(user);
        lease.setWorkspaceId(workspace);
        lease.setProviderConnectionId(connectionId);
        lease.setProviderId("fixture");
        lease.setModel("model");
        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.fromString(connectionId));
        connection.setProviderId("fixture");
        connection.setBaseUrl("http://127.0.0.1:8888/v1");
        connection.setRevision(1);
        connection.setApiTypeId("embed");
        connection.setApiTypeVersion(1);
        LlmRunSnapshotPort runs = mock(LlmRunSnapshotPort.class);
        when(runs.findById(runId)).thenReturn(Optional.of(new LlmRunSnapshot(
                runId, null, workspace, user, null, null)));
        ProviderCredentialLeaseRepository repository = mock(ProviderCredentialLeaseRepository.class);
        when(repository.findByLeaseHash(any())).thenReturn(Optional.of(lease));
        ProviderConnectionService connections = mock(ProviderConnectionService.class);
        when(connections.requireUsableForOwner(connectionId, user, workspace)).thenReturn(connection);
        ApiInputTypeService types = mock(ApiInputTypeService.class);
        when(types.require("embed", 1)).thenReturn(Map.of("operation", "embedding", "shape", "openai-embeddings",
                "path", "/embeddings", "requiredBaseSuffix", "/v1", "authScheme", "bearer"));
        when(leases.redeem(any())).thenReturn(new ProviderCredentialLeaseService.CredentialGrant(
                "fixture", "openai", "model", connection.getBaseUrl(), "fixture-key", 1L,
                null, java.util.List.of(), "key", "embed", 1, "embedding", false, false));
        resolver = new LlmDispatchResolver(runs,
                new LlmDispatchBindingAdapter(connections, mock(ProviderCredentialAccess.class),
                        leases, repository, types), new ObjectMapper(),
                new com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy("127.0.0.1", true));
        request = new LlmDispatchRequest(runId.toString(), "embed", 1, 1L,
                Base64.getEncoder().encodeToString("{\"model\":\"model\"}".getBytes(StandardCharsets.UTF_8)),
                "fixture-lease");
    }

    @Test
    void matchingRunUsesExistingRedeemGate() {
        assertEquals(runId, resolver.resolve(request, "embedding").run().id());
        ArgumentCaptor<ProviderCredentialLeaseService.RedeemRequest> captured =
                ArgumentCaptor.forClass(ProviderCredentialLeaseService.RedeemRequest.class);
        verify(leases).redeem(captured.capture());
        assertEquals(runId.toString(), captured.getValue().runId());
    }

    @Test
    void unboundLeaseIsRejectedBeforeRedemption() {
        lease.setRunId(null);
        assertEquals("LEASE_IDENTITY_MISMATCH",
                assertThrows(LlmDispatchException.class, () -> resolver.resolve(request, "embedding")).code());
        verify(leases, never()).redeem(any());
    }

    @Test
    void differentRunIsRejectedBeforeRedemption() {
        lease.setRunId(UUID.randomUUID().toString());
        assertEquals("LEASE_IDENTITY_MISMATCH",
                assertThrows(LlmDispatchException.class, () -> resolver.resolve(request, "embedding")).code());
        verify(leases, never()).redeem(any());
    }

    @Test
    void differentWorkspaceIsRejectedBeforeRedemption() {
        lease.setWorkspaceId(UUID.randomUUID().toString());
        assertEquals("LEASE_IDENTITY_MISMATCH",
                assertThrows(LlmDispatchException.class, () -> resolver.resolve(request, "embedding")).code());
        verify(leases, never()).redeem(any());
    }

    @Test
    void expiredLeaseIsRejectedByExistingRedeemGate() {
        when(leases.redeem(any())).thenThrow(new IllegalArgumentException("expired"));
        assertEquals("PROVIDER_CREDENTIAL_LEASE_INVALID",
                assertThrows(LlmDispatchException.class, () -> resolver.resolve(request, "embedding")).code());
    }
}
