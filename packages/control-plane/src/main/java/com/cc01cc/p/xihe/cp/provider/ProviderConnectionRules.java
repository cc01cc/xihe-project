package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.credentials.CredentialService;
import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Input validation and canonicalization rules for provider connections. */
final class ProviderConnectionRules {
    private static final Logger logger = LoggerFactory.getLogger(ProviderConnectionRules.class);
    private static final Pattern CONNECTION_KEY_PATTERN =
            Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final int MODEL_DISCOVERY_URL_MAX_LENGTH = 2048;
    private static final int LABEL_MAX_CODE_POINTS = 40;
    private final ProviderConnectionRepository repository;
    private final ApiInputTypeService apiTypes;
    private final OutboundUrlPolicy outboundUrlPolicy;
    private final ObjectMapper objectMapper;
    private final CredentialService credentialService;
    private final ProviderCredentialAccess credentialAccess;
    private final ProviderConnectionAuthority authority;

    ProviderConnectionRules(ProviderConnectionRepository repository, ApiInputTypeService apiTypes,
                            OutboundUrlPolicy outboundUrlPolicy, ObjectMapper objectMapper,
                            CredentialService credentialService, ProviderCredentialAccess credentialAccess,
                            ProviderConnectionAuthority authority) {
        this.repository = repository;
        this.apiTypes = apiTypes;
        this.outboundUrlPolicy = outboundUrlPolicy;
        this.objectMapper = objectMapper;
        this.credentialService = credentialService;
        this.credentialAccess = credentialAccess;
        this.authority = authority;
    }

    String requireConnectionKey(String value) {
        if (value == null || value.isBlank() || value.length() > 64
                || !CONNECTION_KEY_PATTERN.matcher(value).matches()) {
            throw new ProviderConnectionService.KeyInvalidException(
                    "Connection key must be a 1-64 character lowercase slug");
        }
        return value;
    }

    String requireModelDiscovery(String value) {
        return ModelDiscoveryProfile.parse(value).wireValue();
    }

    String requireModelDiscoveryUrl(String value) {
        String normalized = value.trim();
        if (normalized.length() > MODEL_DISCOVERY_URL_MAX_LENGTH) {
            throw new ProviderConnectionService.ModelDiscoveryUrlInvalidException(
                    "modelDiscoveryUrl must be at most 2048 characters");
        }
        try {
            URI uri = URI.create(normalized);
            String scheme = uri.getScheme();
            if (scheme == null
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                throw new ProviderConnectionService.ModelDiscoveryUrlInvalidException(
                        "modelDiscoveryUrl must use http or https");
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new ProviderConnectionService.ModelDiscoveryUrlInvalidException(
                        "modelDiscoveryUrl must be an absolute URL with a host");
            }
            outboundUrlPolicy.requireSafe(normalized, "modelDiscoveryUrl", true);
        } catch (IllegalArgumentException e) {
            if (e instanceof ProviderConnectionService.ModelDiscoveryUrlInvalidException invalid) {
                throw invalid;
            }
            throw new ProviderConnectionService.ModelDiscoveryUrlInvalidException(e.getMessage());
        }
        return normalized;
    }

    static String ignoredReason(String modelDiscovery) {
        return "modelDiscoveryUrl is ignored because modelDiscovery is " + modelDiscovery
                + "; it only applies to auto or remote-models";
    }

    boolean isCrossOrigin(String modelDiscovery, String baseUrl, String url) {
        if (!ModelDiscoveryProfile.parse(modelDiscovery).usesDiscoveryUrl()
                || url == null || url.isBlank() || baseUrl == null || baseUrl.isBlank()) {
            return false;
        }
        try {
            return outboundUrlPolicy.isCrossOrigin(
                    URI.create(baseUrl.trim()), URI.create(url.trim()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    String normalizeBaseUrl(String input, JsonNode definition) {
        if (input != null && !input.isBlank()) {
            return input.trim().replaceAll("/$", "");
        }
        JsonNode value = definition.get("defaultBaseUrl");
        return value == null || value.isNull() ? null : value.asText().replaceAll("/$", "");
    }

    void validateBaseUrl(String value, String apiTypeId, int apiTypeVersion) {
        if (value == null || value.isBlank()) {
            return;
        }
        try {
            URI uri = URI.create(value);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
                throw new IllegalArgumentException("Base URL must use http or https");
            }
            if (uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException("Base URL must not contain credentials, query or fragment");
            }
            if (value.length() > 2048) {
                throw new IllegalArgumentException("Base URL is too long");
            }
            String requiredSuffix = apiTypes.requiredBaseSuffix(apiTypeId, apiTypeVersion);
            if (!requiredSuffix.isEmpty() && !value.endsWith(requiredSuffix)) {
                boolean versionedPath = value.matches(".*/v\\d+[A-Za-z0-9]*(/openai)?$");
                if (!versionedPath) {
                    throw new IllegalArgumentException(
                            "Base URL must end with the API Type path prefix " + requiredSuffix);
                }
            }
            if (ApiTypeShapes.DASHSCOPE_MULTIMODAL_EMBEDDING.equals(apiTypes.shape(apiTypeId, apiTypeVersion))) {
                String host = uri.getHost();
                if (host == null || !host.equalsIgnoreCase("dashscope.aliyuncs.com")) {
                    throw new IllegalArgumentException(
                            "This embedding API Type only supports the pinned dashscope.aliyuncs.com host");
                }
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid provider Base URL", e);
        }
        outboundUrlPolicy.requireSafe(value, "Base URL", true);
    }

    boolean originChanged(
            ProviderConnection connection, String originalBaseUrl, String originalModelDiscoveryUrl) {
        return originChanged(originalBaseUrl, connection.getBaseUrl())
                || originChanged(originalModelDiscoveryUrl, connection.getModelDiscoveryUrl());
    }

    boolean originChanged(String before, String after) {
        if (java.util.Objects.equals(before, after)) {
            return false;
        }
        if (before == null || before.isBlank() || after == null || after.isBlank()) {
            return true;
        }
        try {
            return !outboundUrlPolicy.isSameOrigin(URI.create(before), URI.create(after));
        } catch (IllegalArgumentException malformed) {
            return true;
        }
    }

    UUID resolveCredentialLink(String apiKey, String credentialId, String scope,
                               String userId, String workspaceId, String label) {
        if (apiKey != null) {
            return credentialService.create(
                    new com.cc01cc.p.xihe.cp.credentials.CredentialService.CreateRequest(
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.OWNER_USER,
                            userId,
                            label,
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.KIND_TOKEN,
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.TIER_LEASE,
                            com.cc01cc.p.xihe.cp.credentials.CredentialService.SecretPayload.ofToken(apiKey)),
                    userId).getId();
        }
        if (credentialId != null) {
            UUID linked = requireCredentialId(credentialId);
            if (ProviderConnection.OWNER_INSTANCE.equals(scope)) {
                authority.requireInstanceOwnCredential(linked, userId);
            } else {
                credentialAccess.requireUsable(linked, userId, workspaceId);
            }
            return linked;
        }
        return null;
    }

    UUID requireCredentialId(String value) {
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("credentialId must be a UUID", e);
        }
    }

    String serializeModels(List<String> models) {
        if (models == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(models);
        } catch (Exception e) {
            throw new IllegalArgumentException("Manual model list is invalid", e);
        }
    }

    List<String> readManualModels(ProviderConnection connection) {
        String value = connection.getManualModels();
        if (value == null || value.isBlank()) {
            return List.of();
        }
        try {
            List<String> models = objectMapper.readValue(value, new TypeReference<List<String>>() {});
            if (models == null) {
                throw new IllegalStateException("Stored manual model list is invalid");
            }
            return models;
        } catch (tools.jackson.core.JacksonException e) {
            logger.warn("Manual model list read failed connectionId={} errorType={}",
                    connection.getId(), e.getClass().getSimpleName());
            throw new IllegalStateException("Stored manual model list is invalid", e);
        }
    }

    String requireLabel(String value) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.isEmpty()) {
            throw new ProviderConnectionService.LabelInvalidException("Connection label is required");
        }
        if (normalized.codePointCount(0, normalized.length()) > LABEL_MAX_CODE_POINTS) {
            throw new ProviderConnectionService.LabelInvalidException(
                    "Connection label must be at most 40 characters");
        }
        if (containsControlCharacter(normalized)) {
            throw new ProviderConnectionService.LabelInvalidException(
                    "Connection label must not contain control characters");
        }
        return normalized;
    }

    private static boolean containsControlCharacter(String value) {
        return value.codePoints().anyMatch(codePoint ->
                Character.isISOControl(codePoint) || codePoint == 0x2028 || codePoint == 0x2029);
    }

    void requireUniqueLabel(String ownerType, String ownerId, String providerId,
                            String label, UUID excludeId) {
        String normalized = normalizeLabelKey(label);
        Set<UUID> seen = new HashSet<>();
        List<ProviderConnection> candidates = new ArrayList<>(
                repository.findByOwnerTypeAndOwnerId(ownerType, ownerId));
        candidates.addAll(repository.findByOwnerTypeAndOwnerIdAndProviderId(
                ownerType, ownerId, providerId));
        for (ProviderConnection existing : candidates) {
            if (existing.getId() != null && !seen.add(existing.getId())) {
                continue;
            }
            if (excludeId != null && excludeId.equals(existing.getId())) {
                continue;
            }
            if (normalizeLabelKey(existing.getLabel()).equals(normalized)) {
                throw new ProviderConnectionService.LabelConflictException(label);
            }
        }
    }

    ProviderConnection saveAndFlushTranslatingLabelConflict(ProviderConnection connection) {
        try {
            return repository.saveAndFlush(connection);
        } catch (DataIntegrityViolationException e) {
            if (isLabelUniquenessViolation(e)) {
                throw new ProviderConnectionService.LabelConflictException(connection.getLabel());
            }
            throw e;
        }
    }

    private static boolean isLabelUniquenessViolation(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.hibernate.exception.ConstraintViolationException constraint
                    && constraint.getConstraintName() != null) {
                String name = constraint.getConstraintName();
                return "uq_provider_connections_owner_label".equals(name)
                        || "uq_provider_connections_owner_provider_label".equals(name);
            }
        }
        return false;
    }

    private static String normalizeLabelKey(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
