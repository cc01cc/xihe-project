package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ProviderConnectionProfileService {

    private final ProviderConnectionProfileRepository repository;
    private final ProviderConnectionProfileCodec codec;
    private final ProviderCatalogService catalog;
    private final OutboundUrlPolicy outboundUrlPolicy;

    public ProviderConnectionProfileService(
            ProviderConnectionProfileRepository repository,
            ProviderConnectionProfileCodec codec,
            ProviderCatalogService catalog,
            OutboundUrlPolicy outboundUrlPolicy) {
        this.repository = repository;
        this.codec = codec;
        this.catalog = catalog;
        this.outboundUrlPolicy = outboundUrlPolicy;
    }

    @Transactional(readOnly = true)
    public ProviderConnectionProfileDocument read(UUID connectionId) {
        return repository.findById(connectionId)
                .map(ProviderConnectionProfileEntity::getProfileJson)
                .map(codec::decode)
                .orElseGet(ProviderConnectionProfileDocument::legacy);
    }

    public ModelDiscoveryProfile discovery(ProviderConnection connection) {
        return ModelDiscoveryProfile.parse(connection.getModelDiscovery());
    }

    public ProviderCapabilityProfile capability(ProviderConnection connection) {
        ProviderConnectionProfileDocument document = read(connection.getId());
        ProviderConnectionProfileDocument.Capability saved = document.capability();
        ProviderConnectionProfileDocument.CapabilityOverrides overrides = saved.overrides();
        String evidence = saved.evidence();
        if (evidence == null || evidence.startsWith("V244_LEGACY")) {
            overrides = new ProviderConnectionProfileDocument.CapabilityOverrides(null, null, null);
            evidence = "provider-catalog:" + connection.getProviderId() + ":"
                    + connection.getApiTypeId() + "@" + connection.getApiTypeVersion();
        }
        return ProviderCapabilityProfile.resolve(
                catalog, connection.getProviderId(), connection.getApiTypeId(),
                connection.getApiTypeVersion(), overrides.toExplicit(evidence));
    }

    @Transactional
    public ProviderConnectionProfileDocument persistDerived(ProviderConnection connection) {
        return persistDerived(connection, null, null);
    }

    /**
     * Persist the derived profile together with optional connection-owned input.
     * {@code null} keeps the stored value; an empty map clears transport headers,
     * and an all-null override clears the explicit capability override.
     */
    @Transactional
    public ProviderConnectionProfileDocument persistDerived(
            ProviderConnection connection,
            Map<String, String> transportHeaders,
            ProviderConnectionProfileDocument.CapabilityOverrides capabilityOverrides) {
        ProviderConnectionProfileDocument derived = derive(
                connection, read(connection.getId()), transportHeaders, capabilityOverrides);
        ProviderConnectionProfileEntity entity = repository.findById(connection.getId())
                .orElseGet(ProviderConnectionProfileEntity::new);
        entity.setConnectionId(connection.getId());
        entity.setProfileVersion(ProviderConnectionProfileDocument.SCHEMA_VERSION);
        entity.setProfileJson(codec.encode(derived));
        repository.save(entity);
        return derived;
    }

    private ProviderConnectionProfileDocument derive(
            ProviderConnection connection,
            ProviderConnectionProfileDocument existing,
            Map<String, String> transportHeaders,
            ProviderConnectionProfileDocument.CapabilityOverrides capabilityOverrides) {
        EndpointEvidence endpoint = endpoint(connection);
        ProviderConnectionProfileDocument.CapabilityOverrides overrides =
                capabilityOverrides != null
                        ? capabilityOverrides
                        : existing.capability().overrides();
        ProviderCapabilityProfile capability = capability(connection, existing, overrides);
        Map<String, String> headers = transportHeaders != null
                ? ProviderTransportHeaders.custom(transportHeaders)
                : existing.transportHeaders();
        return new ProviderConnectionProfileDocument(
                ProviderConnectionProfileDocument.SCHEMA_VERSION,
                new ProviderConnectionProfileDocument.Endpoint(
                        endpoint.mode(), endpoint.allowlist()),
                new ProviderConnectionProfileDocument.Capability(
                        capability.id(), capability.chat(), capability.streaming(),
                        capability.tools(), capability.vision(), capability.embedding(),
                        capability.evidence(), overrides),
                headers);
    }

    private ProviderCapabilityProfile capability(
            ProviderConnection connection,
            ProviderConnectionProfileDocument existing,
            ProviderConnectionProfileDocument.CapabilityOverrides overrides) {
        ProviderConnectionProfileDocument.Capability saved = existing.capability();
        String evidence = saved == null ? "" : saved.evidence();
        if (evidence == null || evidence.isBlank() || evidence.startsWith("V244_LEGACY")) {
            if (overrides == null || !overrides.hasValues()) {
                overrides = new ProviderConnectionProfileDocument.CapabilityOverrides(
                        null, null, null);
            }
            evidence = "provider-profile:derived";
        }
        return ProviderCapabilityProfile.resolve(
                catalog, connection.getProviderId(), connection.getApiTypeId(),
                connection.getApiTypeVersion(), overrides.toExplicit(evidence));
    }

    public Map<String, String> transportHeaders(ProviderConnection connection) {
        return read(connection.getId()).transportHeaders();
    }

    private EndpointEvidence endpoint(ProviderConnection connection) {
        List<EndpointEvidence> candidates = new ArrayList<>();
        addEndpoint(candidates, connection.getBaseUrl(), "Base URL");
        ModelDiscoveryProfile discovery = discovery(connection);
        if (discovery.usesDiscoveryUrl() && connection.getModelDiscoveryUrl() != null) {
            addEndpoint(candidates, connection.getModelDiscoveryUrl(), "modelDiscoveryUrl");
        }
        if (candidates.isEmpty()) {
            return new EndpointEvidence("catalog", List.of());
        }
        String mode = candidates.stream()
                .max(Comparator.comparingInt(candidate -> endpointRank(candidate.mode())))
                .map(EndpointEvidence::mode)
                .orElse("catalog");
        List<String> allowlist = new LinkedHashSet<>(candidates.stream()
                .flatMap(candidate -> candidate.allowlist().stream())
                .toList()).stream().sorted().toList();
        return new EndpointEvidence(mode, allowlist);
    }

    private void addEndpoint(List<EndpointEvidence> candidates, String value, String field) {
        if (value == null || value.isBlank()) {
            return;
        }
        URI safe = outboundUrlPolicy.requireSafe(value, field, true);
        String authority = authority(safe);
        try {
            ProviderEndpointProfile resolved =
                    ProviderEndpointProfile.resolve(outboundUrlPolicy, value, field);
            String mode = switch (resolved.endpointClass()) {
                case LOOPBACK -> "local";
                case PRIVATE -> "private";
                case PUBLIC -> "public";
            };
            candidates.add(new EndpointEvidence(mode, List.of(authority)));
        } catch (IllegalArgumentException unresolved) {
            if (!isDnsFailure(unresolved)) {
                throw unresolved;
            }
            candidates.add(new EndpointEvidence("catalog", List.of(authority)));
        }
    }

    private static boolean isDnsFailure(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current.getMessage() != null
                    && current.getMessage().contains("DNS lookup failed")) {
                return true;
            }
        }
        return false;
    }

    private static int endpointRank(String mode) {
        return switch (mode) {
            case "local" -> 3;
            case "private" -> 2;
            case "public" -> 1;
            default -> 0;
        };
    }

    private static String authority(URI uri) {
        String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        if (host.contains(":")) {
            host = "[" + host + "]";
        }
        int port = uri.getPort();
        if (port < 0) {
            port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        }
        return host + ":" + port;
    }

    private record EndpointEvidence(String mode, List<String> allowlist) {
    }
}
