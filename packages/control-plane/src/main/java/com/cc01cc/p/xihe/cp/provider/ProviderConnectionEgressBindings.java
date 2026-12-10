package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * Read-only projection of an existing provider connection into egress-DLP
 * binding facts. A credential may be shared by several connections; the
 * resolver returns one only when every connection that links the credential
 * agrees on the same host, so an ambiguous binding can never become a pass.
 */
@Component
public class ProviderConnectionEgressBindings implements EgressDlpPolicy.BindingResolver {

    private final ProviderConnectionRepository connections;

    public ProviderConnectionEgressBindings(ProviderConnectionRepository connections) {
        this.connections = connections;
    }

    @Override
    public Optional<EgressDlpPolicy.BindingFacts> find(String credentialId) {
        if (credentialId == null || credentialId.isBlank()) {
            return Optional.empty();
        }
        java.util.UUID id;
        try {
            id = java.util.UUID.fromString(credentialId);
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
        return bindingFor(credentialId, connections.findByCredentialId(id));
    }

    static Optional<EgressDlpPolicy.BindingFacts> bindingFor(
            String credentialId, List<ProviderConnection> linked) {
        if (linked == null || linked.isEmpty()) {
            return Optional.empty();
        }
        String host = null;
        for (ProviderConnection connection : linked) {
            String candidate = connection == null ? ""
                    : EgressDlpPolicy.hostFromUrl(connection.getBaseUrl());
            if (candidate.isBlank()) {
                return Optional.empty();
            }
            if (host == null) {
                host = candidate;
            } else if (!host.equals(candidate)) {
                return Optional.empty();
            }
        }
        return Optional.of(new EgressDlpPolicy.BindingFacts(credentialId, host));
    }
}
