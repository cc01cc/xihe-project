package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderCredentialLease;
import com.cc01cc.p.xihe.cp.llm.LlmDispatchBindingPort;
import com.cc01cc.p.xihe.cp.llm.LlmDispatchException;
import com.cc01cc.p.xihe.cp.llm.LlmDispatchRequest;
import com.cc01cc.p.xihe.cp.llm.LlmRunSnapshot;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionProfileService;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialAccess;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseService;
import com.cc01cc.p.xihe.cp.proxy.ProxyExitKind;
import com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService;
import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderCredentialLeaseRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * Provider-facing adapter for LLM transport's identity and wire-binding contract.
 *
 * <p>All connection, lease and apiType checks stay in the provider-owned services. LLM transport
 * receives only non-secret binding facts plus the per-attempt key, so it never imports a provider
 * entity or repository.</p>
 */
@Component
public class LlmDispatchBindingAdapter implements LlmDispatchBindingPort {

    private final ProviderConnectionService connections;
    private final ProviderCredentialAccess credentials;
    private final ProviderCredentialLeaseService leases;
    private final ProviderCredentialLeaseRepository leaseRepository;
    private final ApiInputTypeService apiTypes;
    private final ProxyPolicyService proxyPolicies;
    @org.springframework.beans.factory.annotation.Autowired
    private ProviderConnectionProfileService connectionProfiles;

    @Autowired
    public LlmDispatchBindingAdapter(ProviderConnectionService connections,
                                     ProviderCredentialAccess credentials,
                                     ProviderCredentialLeaseService leases,
                                     ProviderCredentialLeaseRepository leaseRepository,
                                     ApiInputTypeService apiTypes,
                                     ProxyPolicyService proxyPolicies) {
        this.connections = connections;
        this.credentials = credentials;
        this.leases = leases;
        this.leaseRepository = leaseRepository;
        this.apiTypes = apiTypes;
        this.proxyPolicies = proxyPolicies;
    }

    /** Test seam for transport-only fixtures that do not wire the proxy policy service. */
    public LlmDispatchBindingAdapter(ProviderConnectionService connections,
                                     ProviderCredentialAccess credentials,
                                     ProviderCredentialLeaseService leases,
                                     ProviderCredentialLeaseRepository leaseRepository,
                                     ApiInputTypeService apiTypes) {
        this(connections, credentials, leases, leaseRepository, apiTypes, null);
    }

    @Override
    public Binding resolveRun(LlmDispatchRequest request, LlmRunSnapshot run,
                              String expectedOperation) {
        ProviderConnection connection;
        try {
            connection = connections.requireUsableForOwner(
                    run.providerConnectionId(), run.userId(), run.workspaceId());
        } catch (IllegalArgumentException notUsable) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_CONNECTION_UNAVAILABLE",
                    "provider connection is not ready or not accessible");
        }
        long revision = request.connectionRevision();
        if ((run.connectionRevision() != null && run.connectionRevision() != revision)
                || connection.getRevision() != revision) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "STALE_PROVIDER_CONNECTION",
                    "provider connection revision mismatch");
        }
        if (!request.apiTypeId().equals(connection.getApiTypeId())
                || connection.getApiTypeVersion() != request.apiTypeVersion()) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_MISMATCH",
                    "provider connection is bound to a different API Type");
        }
        String apiKey = connection.getCredentialId() == null
                ? null
                : credentials.decryptForDelivery(connection.getCredentialId());
        return new Binding(
                connection.getId().toString(),
                connection.getProviderId(),
                connection.getBaseUrl(),
                connection.getRevision(),
                connection.getApiTypeId(),
                connection.getApiTypeVersion(),
                apiTypes.require(request.apiTypeId(), request.apiTypeVersion()),
                apiKey,
                run.userId(),
                run.workspaceId(),
                run.sessionId(),
                headers(connection),
                frozenProxy(run.id()));
    }

    @Override
    public LeaseBinding resolveLease(LlmDispatchRequest request, String expectedOperation, LlmRunSnapshot run) {
        ProviderCredentialLease lease = leaseRepository.findByLeaseHash(leaseHash(request.lease()))
                .orElseThrow(() -> new LlmDispatchException(HttpStatus.CONFLICT,
                        "PROVIDER_CREDENTIAL_LEASE_INVALID", "credential lease not found"));
        if ((run == null && lease.getRunId() != null)
                || (run != null && (!run.id().toString().equals(lease.getRunId())
                || !java.util.Objects.equals(run.workspaceId(), lease.getWorkspaceId())
                || !java.util.Objects.equals(run.userId(), lease.getUserId())))) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "LEASE_IDENTITY_MISMATCH",
                    "credential lease run identity mismatch");
        }
        ProviderConnection connection;
        try {
            connection = connections.requireUsableForOwner(
                    lease.getProviderConnectionId(), lease.getUserId(), lease.getWorkspaceId());
        } catch (IllegalArgumentException notUsable) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_CONNECTION_UNAVAILABLE",
                    "provider connection is not ready or not accessible");
        }
        long revision = request.connectionRevision() != null
                ? request.connectionRevision()
                : connection.getRevision();
        ProviderCredentialLeaseService.CredentialGrant grant;
        try {
            grant = leases.redeem(new ProviderCredentialLeaseService.RedeemRequest(
                    request.lease(), run == null ? null : run.id().toString(), lease.getProviderConnectionId(),
                    lease.getProviderId(), lease.getModel(), revision));
        } catch (CpApiException conflict) {
            throw new LlmDispatchException(conflict.getStatus(), conflict.getCode(), conflict.getMessage());
        } catch (IllegalArgumentException rejected) {
            throw new LlmDispatchException(HttpStatus.CONFLICT,
                    "PROVIDER_CREDENTIAL_LEASE_INVALID", rejected.getMessage());
        }
        if (!request.apiTypeId().equals(grant.apiTypeId())
                || grant.apiTypeVersion() != request.apiTypeVersion()) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_MISMATCH",
                    "credential lease is bound to a different API Type");
        }
        Binding binding = new Binding(
                connection.getId().toString(),
                connection.getProviderId(),
                connection.getBaseUrl(),
                connection.getRevision(),
                connection.getApiTypeId(),
                connection.getApiTypeVersion(),
                apiTypes.require(request.apiTypeId(), request.apiTypeVersion()),
                grant.apiKey(),
                lease.getUserId(),
                lease.getWorkspaceId(),
                lease.getSessionId(),
                headers(connection),
                run == null ? storedProxy(connection) : frozenProxy(run.id()));
        return new LeaseBinding(binding, grant.apiTypeId(), grant.apiTypeVersion());
    }

    /**
     * Run dispatch consumes only the admission-time row. A missing row is fail-closed: resolving
     * the live connection or policy here would make a later edit change an already admitted Run.
     */
    private ProxySelection frozenProxy(java.util.UUID runId) {
        if (proxyPolicies == null) {
            return ProxySelection.systemValue();
        }
        return proxyPolicies.frozenRun(runId, ProxyExitKind.PROVIDER_CONNECTION)
                .map(ProxyPolicyService.FreezeView::selection)
                .map(ProxySelection::parse)
                .orElseThrow(() -> new LlmDispatchException(
                        HttpStatus.CONFLICT, "PROVIDER_PROXY_NOT_FROZEN",
                        "provider proxy selection is not frozen for this Run"));
    }

    /**
     * A connection-scoped lease has no Run to freeze. Honor only the connection's already stored
     * explicit choice; never resolve the instance/workspace/session default here.
     */
    private static ProxySelection storedProxy(ProviderConnection connection) {
        String stored = connection.getProxySelection();
        return stored == null || stored.isBlank()
                ? ProxySelection.systemValue()
                : ProxySelection.parse(stored);
    }

    private java.util.Map<String, String> headers(ProviderConnection connection) {
        return connectionProfiles == null
                ? java.util.Map.of() : connectionProfiles.transportHeaders(connection);
    }

    /** Mirrors ProviderCredentialLeaseService: sha256(token) as url-safe base64 without padding. */
    private static String leaseHash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
