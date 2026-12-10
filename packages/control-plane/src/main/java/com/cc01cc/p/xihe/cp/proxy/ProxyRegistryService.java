package com.cc01cc.p.xihe.cp.proxy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * D-2004 §2: CRUD for the instance proxy registry.
 *
 * <p>Invariants enforced here, not left to callers:
 * <ul>
 *   <li>the key is unique and its shape is fixed (the same regex the migration CHECK uses);</li>
 *   <li>{@code socks5h} is rejected, never coerced to {@code socks5};</li>
 *   <li>{@code credentialId} must reference a live credential row — no second secret store and no
 *       plaintext value on the registry row;</li>
 *   <li>a disabled entry can be kept for audit, but policies cannot select it;</li>
 *   <li>deleting an entry that a policy or a frozen Run still references is refused, because a
 *       frozen Run must keep resolving to the target it froze against.</li>
 * </ul>
 *
 * <p>Health is recorded state, not a probe. This foundation slice does not reach the network;
 * an egress lane that owns an actual test-connection call updates {@code health_status}/
 * {@code health_message}/{@code health_checked_at} through {@link #recordHealth}.</p>
 */
@Service
public class ProxyRegistryService {

    private static final int MAX_KEY_LENGTH = 64;
    private static final int MAX_LABEL_LENGTH = 255;
    private static final int MAX_HOST_LENGTH = 255;
    private static final int MAX_HEALTH_MESSAGE_LENGTH = 512;

    private final ProxyRegistryRepository registry;
    private final ProxyInstancePolicyRepository instancePolicies;
    private final ProxyWorkspacePolicyRepository workspacePolicies;
    private final ProxySessionSelectionRepository sessionSelections;
    private final ProxyRunFreezeRepository runFreezes;
    private final CredentialRepository credentials;
    private final AuditLogger audit;

    public ProxyRegistryService(ProxyRegistryRepository registry,
                                ProxyInstancePolicyRepository instancePolicies,
                                ProxyWorkspacePolicyRepository workspacePolicies,
                                ProxySessionSelectionRepository sessionSelections,
                                ProxyRunFreezeRepository runFreezes,
                                CredentialRepository credentials,
                                AuditLogger audit) {
        this.registry = registry;
        this.instancePolicies = instancePolicies;
        this.workspacePolicies = workspacePolicies;
        this.sessionSelections = sessionSelections;
        this.runFreezes = runFreezes;
        this.credentials = credentials;
        this.audit = audit;
    }

    /** One registry row as the API exposes it. Credentials are projected as a reference only. */
    public record ProxyView(String id, String proxyKey, String label, String protocol,
                            String host, int port, String credentialId, List<String> noProxy,
                            String exitKind, String healthStatus, String healthMessage,
                            String healthCheckedAt, boolean enabled, long revision) {
        static ProxyView of(ProxyRegistryEntry entry) {
            return new ProxyView(
                    entry.getId() == null ? null : entry.getId().toString(),
                    entry.getProxyKey(), entry.getLabel(), entry.getProtocol(),
                    entry.getHost(), entry.getPort(),
                    entry.getCredentialId() == null ? null : entry.getCredentialId().toString(),
                    entry.getNoProxy(), entry.getExitKind(),
                    entry.getHealthStatus(), entry.getHealthMessage(),
                    entry.getHealthCheckedAt() == null ? null : entry.getHealthCheckedAt().toString(),
                    entry.isEnabled(), entry.getRevision());
        }
    }

    /** Create/update request; validation happens in the service, not in the controller. */
    public record UpsertRequest(String proxyKey, String label, String protocol, String host,
                                Integer port, String credentialId, List<String> noProxy,
                                ProxyExitKind exitKind, Boolean enabled) {}

    @Transactional
    public ProxyView create(String actorId, UpsertRequest request) {
        if (request == null) {
            throw ProxyProblem.invalid("proxy registry request is required");
        }
        String key = validateKey(request.proxyKey());
        if (registry.countByProxyKey(key) > 0) {
            throw ProxyProblem.keyConflict(key);
        }
        ProxyRegistryEntry entry = new ProxyRegistryEntry();
        entry.setId(UUID.randomUUID());
        entry.setProxyKey(key);
        applyCommon(entry, request);
        entry.setHealthStatus(ProxyRegistryEntry.HEALTH_UNKNOWN);
        registry.save(entry);
        audit.recordInstanceDurableChange(actorId, "proxy_registry_create",
                "proxy_registry", entry.getId().toString(),
                "key=" + key + " exit=" + entry.getExitKind());
        return ProxyView.of(entry);
    }

    @Transactional
    public ProxyView update(String actorId, String proxyKey, UpsertRequest request) {
        String key = validateKey(proxyKey);
        ProxyRegistryEntry entry = registry.findByProxyKey(key)
                .orElseThrow(() -> ProxyProblem.notFound(key));
        if (request == null) {
            throw ProxyProblem.invalid("proxy registry request is required");
        }
        if (request.proxyKey() != null && !key.equals(validateKey(request.proxyKey()))) {
            throw ProxyProblem.invalid("proxy key cannot be changed in place; create a new entry");
        }
        applyCommon(entry, request);
        entry.setRevision(entry.getRevision() + 1);
        registry.save(entry);
        audit.recordInstanceDurableChange(actorId, "proxy_registry_update",
                "proxy_registry", entry.getId().toString(),
                "key=" + key + " revision=" + entry.getRevision());
        return ProxyView.of(entry);
    }

    @Transactional
    public void delete(String actorId, String proxyKey) {
        String key = validateKey(proxyKey);
        ProxyRegistryEntry entry = registry.findByProxyKey(key)
                .orElseThrow(() -> ProxyProblem.notFound(key));
        String wireSelection = ProxySelection.of(key).wireValue();
        if (isReferenced(key, wireSelection)) {
            throw ProxyProblem.inUse(key);
        }
        registry.delete(entry);
        audit.recordInstanceDurableChange(actorId, "proxy_registry_delete",
                "proxy_registry", entry.getId().toString(), "key=" + key);
    }

    @Transactional(readOnly = true)
    public ProxyView get(String proxyKey) {
        return ProxyView.of(registry.findByProxyKey(validateKey(proxyKey))
                .orElseThrow(() -> ProxyProblem.notFound(proxyKey)));
    }

    @Transactional(readOnly = true)
    public List<ProxyView> list(ProxyExitKind exitKind) {
        List<ProxyRegistryEntry> rows = exitKind == null
                ? registry.findAll()
                : registry.findByExitKindOrderByProxyKeyAsc(exitKind.wireName());
        return rows.stream().map(ProxyView::of).toList();
    }

    /**
     * Resolves a registry row for a known key and verifies it belongs to the requested exit kind
     * and is enabled. Used by the selection services before they accept a key.
     */
    @Transactional(readOnly = true)
    public ProxyRegistryEntry requireEnabled(String proxyKey, ProxyExitKind exitKind) {
        ProxyRegistryEntry entry = registry.findByProxyKey(validateKey(proxyKey))
                .orElseThrow(() -> ProxyProblem.notFound(proxyKey));
        if (!entry.getExitKind().equals(exitKind.wireName())) {
            throw ProxyProblem.outsideInstanceBoundary(
                    "proxy " + proxyKey + " is registered for " + entry.getExitKind()
                            + ", not " + exitKind.wireName());
        }
        if (!entry.isEnabled()) {
            throw ProxyProblem.disabled(proxyKey);
        }
        return entry;
    }

    /** Health write path for the egress lanes that own a real probe. Never touches selection. */
    @Transactional
    public ProxyView recordHealth(String actorId, String proxyKey, String healthStatus,
                                  String healthMessage) {
        if (!List.of(ProxyRegistryEntry.HEALTH_HEALTHY, ProxyRegistryEntry.HEALTH_UNREACHABLE,
                ProxyRegistryEntry.HEALTH_AUTH_FAILED, ProxyRegistryEntry.HEALTH_UNKNOWN)
                .contains(healthStatus)) {
            throw ProxyProblem.invalid("unknown health status: " + healthStatus);
        }
        String key = validateKey(proxyKey);
        ProxyRegistryEntry entry = registry.findByProxyKey(key)
                .orElseThrow(() -> ProxyProblem.notFound(key));
        entry.setHealthStatus(healthStatus);
        entry.setHealthMessage(truncate(healthMessage, MAX_HEALTH_MESSAGE_LENGTH));
        entry.setHealthCheckedAt(Instant.now());
        entry.setRevision(entry.getRevision() + 1);
        registry.save(entry);
        audit.recordInstanceDurableChange(actorId, "proxy_registry_health",
                "proxy_registry", entry.getId().toString(),
                "key=" + key + " status=" + healthStatus);
        return ProxyView.of(entry);
    }

    /** Current maximum registry revision across entries; frozen Runs record it for audit. */
    @Transactional(readOnly = true)
    public long currentRevision() {
        return registry.findAll().stream().mapToLong(ProxyRegistryEntry::getRevision).max().orElse(0L);
    }

    private void applyCommon(ProxyRegistryEntry entry, UpsertRequest request) {
        ProxyProtocol protocol;
        try {
            protocol = ProxyProtocol.parse(request.protocol());
        } catch (IllegalArgumentException invalid) {
            throw ProxyProblem.invalid(invalid.getMessage());
        }
        String host = validateHost(request.host());
        int port = validatePort(request.port());
        String label = request.label() == null || request.label().isBlank()
                ? entry.getProxyKey() : request.label().trim();
        if (label.length() > MAX_LABEL_LENGTH) {
            throw ProxyProblem.invalid("proxy label exceeds " + MAX_LABEL_LENGTH + " characters");
        }
        if (request.exitKind() == null) {
            throw ProxyProblem.invalid("exit kind is required");
        }
        entry.setLabel(label);
        entry.setProtocol(protocol.wireName());
        entry.setHost(host);
        entry.setPort(port);
        entry.setExitKind(request.exitKind().wireName());
        entry.setNoProxy(ProxyNoProxyMatcher.canonicalize(request.noProxy()));
        entry.setCredentialId(validateCredential(request.credentialId()));
        if (request.enabled() != null) {
            entry.setEnabled(request.enabled());
            if (!request.enabled()) {
                entry.setHealthStatus(ProxyRegistryEntry.HEALTH_DISABLED);
            }
        }
    }

    private UUID validateCredential(String rawCredentialId) {
        if (rawCredentialId == null || rawCredentialId.isBlank()) {
            return null;
        }
        UUID credentialId;
        try {
            credentialId = UUID.fromString(rawCredentialId.trim());
        } catch (IllegalArgumentException invalid) {
            throw ProxyProblem.credentialNotFound(rawCredentialId);
        }
        Credential credential = credentials.findByIdAndDeletedAtIsNull(credentialId)
                .orElseThrow(() -> ProxyProblem.credentialNotFound(rawCredentialId));
        if (!Credential.STATUS_ACTIVE.equals(credential.getStatus())) {
            throw ProxyProblem.credentialUnavailable(rawCredentialId);
        }
        return credentialId;
    }

    private boolean isReferenced(String proxyKey, String wireSelection) {
        for (ProxyInstancePolicy policy : instancePolicies.findAll()) {
            if (policy.getApprovedProxyKeys().contains(proxyKey)) {
                return true;
            }
            if (wireSelection.equals(policy.getDefaultSelection())) {
                return true;
            }
        }
        for (ProxyWorkspacePolicy policy : workspacePolicies.findAll()) {
            if (wireSelection.equals(policy.getSelection())) {
                return true;
            }
        }
        for (ProxySessionSelection selection : sessionSelections.findAll()) {
            if (wireSelection.equals(selection.getSelection())) {
                return true;
            }
        }
        for (ProxyRunFreeze freeze : runFreezes.findAll()) {
            if (wireSelection.equals(freeze.getSelection())) {
                return true;
            }
        }
        return false;
    }

    static String validateKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ProxyProblem.invalid("proxy key is required");
        }
        String key = raw.trim();
        if (key.length() > MAX_KEY_LENGTH) {
            throw ProxyProblem.invalid("proxy key exceeds " + MAX_KEY_LENGTH + " characters");
        }
        if (!key.matches("^[A-Za-z0-9][A-Za-z0-9._-]*$") || key.endsWith(".") || key.endsWith("-")) {
            throw ProxyProblem.invalid("proxy key contains an illegal character: " + raw);
        }
        return key;
    }

    private static String validateHost(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ProxyProblem.invalid("proxy host is required");
        }
        String host = raw.trim().toLowerCase(Locale.ROOT);
        if (host.length() > MAX_HOST_LENGTH) {
            throw ProxyProblem.invalid("proxy host exceeds " + MAX_HOST_LENGTH + " characters");
        }
        if (host.contains("://") || host.contains("/") || host.contains("@")) {
            throw ProxyProblem.invalid("proxy host must be a bare hostname or IP literal");
        }
        return host;
    }

    private static int validatePort(Integer port) {
        if (port == null || port < 1 || port > 65535) {
            throw ProxyProblem.invalid("proxy port must be between 1 and 65535");
        }
        return port;
    }

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }
}
