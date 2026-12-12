package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor;
import com.cc01cc.p.xihe.cp.egress.OutboundHttpResponse;
import com.cc01cc.p.xihe.cp.egress.OutboundTarget;
import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Remote verification state machine for a provider connection. */
final class ProviderConnectionVerification {
    private static final Logger logger = LoggerFactory.getLogger(ProviderConnectionVerification.class);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(8);
    private final ProviderConnectionRepository repository;
    private final ProviderCatalogService catalog;
    private final ProviderCredentialAccess credentialAccess;
    private final ProviderConnectionProfileService connectionProfiles;
    private final OutboundUrlPolicy outboundUrlPolicy;
    private final OutboundHttpExecutor httpExecutor;
    private final ObjectMapper objectMapper;
    private final ProviderConnectionRules rules;
    private final ProviderConnectionAuthority authority;
    private final ProviderConnectionAuditWriter auditWriter;

    ProviderConnectionVerification(ProviderConnectionRepository repository, ProviderCatalogService catalog,
                                   ProviderCredentialAccess credentialAccess,
                                   ProviderConnectionProfileService connectionProfiles,
                                   OutboundUrlPolicy outboundUrlPolicy, OutboundHttpExecutor httpExecutor,
                                   ObjectMapper objectMapper, ProviderConnectionRules rules,
                                   ProviderConnectionAuthority authority,
                                   ProviderConnectionAuditWriter auditWriter) {
        this.repository = repository;
        this.catalog = catalog;
        this.credentialAccess = credentialAccess;
        this.connectionProfiles = connectionProfiles;
        this.outboundUrlPolicy = outboundUrlPolicy;
        this.httpExecutor = httpExecutor;
        this.objectMapper = objectMapper;
        this.rules = rules;
        this.authority = authority;
        this.auditWriter = auditWriter;
    }

    ProviderConnection verify(ProviderConnection connection) {
        String previousStatus = connection.getStatus();
        connection.setStatus(ProviderConnection.STATUS_VERIFYING);
        connection.setLastErrorCode(null);
        repository.saveAndFlush(connection);
        try {
            connectionProfiles.persistDerived(connection);
        } catch (IllegalArgumentException invalidProfile) {
            logger.warn("Provider profile rejected provider={} connectionId={} reason={}",
                    connection.getProviderId(), connection.getId(), invalidProfile.getMessage());
            return markVerificationFailure(
                    connection, "LLM_PROVIDER_PROFILE_INVALID", previousStatus);
        }
        ModelDiscoveryProfile discovery =
                ModelDiscoveryProfile.parse(connection.getModelDiscovery());
        if (!discovery.remoteFirst()) {
            if (connection.getManualModels() == null || connection.getManualModels().isBlank()) {
                return markVerificationFailure(connection, "LLM_MODEL_CATALOG_INVALID", previousStatus);
            }
            return markReady(connection, previousStatus);
        }
        String baseUrl = connection.getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            return markVerificationFailure(connection, "LLM_PROVIDER_BASE_URL_MISSING", previousStatus);
        }
        String modelsUrl = discovery.usesDiscoveryUrl()
                && connection.getModelDiscoveryUrl() != null
                ? connection.getModelDiscoveryUrl()
                : baseUrl.replaceAll("/$", "") + "/models";
        URI modelsUri;
        OutboundTarget modelsTarget;
        try {
            ProviderEndpointProfile.resolve(outboundUrlPolicy, baseUrl, "Base URL");
            modelsTarget = ProviderEndpointProfile.resolve(
                    outboundUrlPolicy, modelsUrl, "modelDiscoveryUrl").target();
            modelsUri = modelsTarget.uri();
        } catch (IllegalArgumentException invalidUrl) {
            logger.warn("Provider verification URL rejected provider={} connectionId={} reason={}",
                    connection.getProviderId(), connection.getId(), invalidUrl.getMessage());
            return markVerificationFailure(connection, "LLM_PROVIDER_URL_INVALID", previousStatus);
        }
        boolean sameOrigin = outboundUrlPolicy.isSameOrigin(URI.create(baseUrl), modelsUri);
        if (connection.getCredentialId() == null
                && catalog.requiresCredential(connection.getProviderId())) {
            return markVerificationFailure(connection, "LLM_CREDENTIALS_INVALID", previousStatus);
        }
        String apiKey = connection.getCredentialId() == null || !sameOrigin ? null
                : ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                        ? credentialAccess.decryptForDelivery(connection.getCredentialId())
                        : credentialAccess.decryptForUse(connection.getCredentialId(),
                                authority.requireUserId(), TenantContext.getWorkspaceId());
        try {
            java.util.Map<String, String> headers = ProviderTransportHeaders.withBearer(
                    ProviderTransportHeaders.withCustom(
                            ProviderTransportHeaders.acceptJson(),
                            connectionProfiles.transportHeaders(connection)),
                    sameOrigin ? apiKey : null);
            ProxySelection selection = storedProxySelection(connection);
            OutboundHttpResponse response = httpExecutor.execute(
                    modelsTarget, selection, "GET", headers, null,
                    Duration.ofSeconds(5), VERIFY_TIMEOUT);
            String responseBody;
            try (InputStream body = response.body()) {
                responseBody = new String(body.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                return markVerificationFailure(connection,
                        apiKey == null ? "LLM_PROVIDER_UNREACHABLE" : "LLM_CREDENTIALS_INVALID",
                        previousStatus);
            }
            if ((response.statusCode() == 404 || response.statusCode() == 405)
                    && discovery.manualFallback() && hasManualModels(connection)) {
                return markReady(connection, previousStatus);
            }
            if (response.statusCode() >= 400) {
                return markVerificationFailure(connection, "LLM_PROVIDER_UNREACHABLE", previousStatus);
            }
            JsonNode body = objectMapper.readTree(responseBody);
            if (body == null || !body.path("data").isArray()) {
                if (discovery.manualFallback() && hasManualModels(connection)) {
                    return markReady(connection, previousStatus);
                }
                return markVerificationFailure(connection, "LLM_MODEL_CATALOG_INVALID", previousStatus);
            }
            return markReady(connection, previousStatus);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return markVerificationFailure(connection, "LLM_PROVIDER_INTERRUPTED", previousStatus);
        } catch (Exception e) {
            logger.warn("Provider verification failed provider={} connectionId={} errorType={}",
                    connection.getProviderId(), connection.getId(), e.getClass().getSimpleName());
            return markVerificationFailure(connection, "LLM_PROVIDER_UNREACHABLE", previousStatus);
        }
    }

    private static boolean hasManualModels(ProviderConnection connection) {
        return connection.getManualModels() != null
                && !connection.getManualModels().isBlank();
    }

    private ProviderConnection markReady(ProviderConnection connection, String previousStatus) {
        ProviderConnection target = currentVerificationTarget(connection);
        if (target == null) {
            return discardSupersededVerification(connection, previousStatus);
        }
        target.setStatus(ProviderConnection.STATUS_READY);
        target.setLastVerifiedAt(Instant.now());
        target.setLastErrorCode(null);
        ProviderConnection saved = repository.save(target);
        auditWriter.audit(saved, "VERIFIED", previousStatus, saved.getStatus());
        return saved;
    }

    private ProviderConnection markVerificationFailure(
            ProviderConnection connection, String code, String previousStatus) {
        ProviderConnection target = currentVerificationTarget(connection);
        if (target == null) {
            return discardSupersededVerification(connection, previousStatus);
        }
        target.setStatus(code.endsWith("CREDENTIALS_INVALID")
                ? ProviderConnection.STATUS_INVALID_CREDENTIALS
                : ProviderConnection.STATUS_UNREACHABLE);
        target.setLastErrorCode(code);
        ProviderConnection saved = repository.save(target);
        auditWriter.audit(saved, "VERIFY_FAILED", previousStatus, saved.getStatus());
        return saved;
    }

    private ProviderConnection currentVerificationTarget(ProviderConnection connection) {
        ProviderConnection current = repository.findById(connection.getId()).orElse(null);
        if (current == null
                || current.getRevision() != connection.getRevision()
                || current.isEnabled() != connection.isEnabled()
                || !java.util.Objects.equals(current.getBaseUrl(), connection.getBaseUrl())
                || !java.util.Objects.equals(
                        current.getCredentialId(), connection.getCredentialId())) {
            return null;
        }
        return current;
    }

    private ProviderConnection discardSupersededVerification(
            ProviderConnection connection, String previousStatus) {
        ProviderConnection current = repository.findById(connection.getId())
                .orElseThrow(() -> new IllegalArgumentException("Provider connection not found"));
        auditWriter.audit(current, "VERIFY_SUPERSEDED", previousStatus, current.getStatus());
        return current;
    }

    private static ProxySelection storedProxySelection(ProviderConnection connection) {
        String selection = connection.getProxySelection();
        return selection == null || selection.isBlank()
                ? ProxySelection.systemValue()
                : ProxySelection.parse(selection);
    }
}
