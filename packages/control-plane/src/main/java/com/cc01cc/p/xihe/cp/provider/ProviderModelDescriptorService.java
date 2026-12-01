package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * CP-owned provider model catalog.
 *
 * <p>task-1736 removed the Agent from this path: CP resolves the caller's
 * visible connections, applies the shared outbound URL policy, decrypts a
 * credential only for its bound origin, and returns the same
 * {@code {providers, models, configRevision}} envelope the UI already consumes.</p>
 */
@Service
public class ProviderModelDescriptorService {

    private static final Logger logger =
            LoggerFactory.getLogger(ProviderModelDescriptorService.class);
    private static final int MAX_CATALOG_BYTES = 2 * 1024 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);
    private static final String READY = "ready";
    private static final String INVALID_CREDENTIALS = "invalid_credentials";
    private static final String INVALID_RESPONSE = "invalid_response";
    private static final String UNREACHABLE = "unreachable";
    private static final String REASON_CREDENTIALS = "LLM_CREDENTIALS_INVALID";
    private static final String REASON_UNREACHABLE = "LLM_PROVIDER_UNREACHABLE";
    private static final String REASON_CATALOG = "LLM_MODEL_CATALOG_INVALID";
    private static final Pattern NON_CHAT_MODEL = Pattern.compile(
            "(?:-|_)(?:asr|tts)(?:[-_].*)?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern IMAGE_MODEL = Pattern.compile(
            "(?:^|[-_])(?:dall[-_]?e|image|imagen|flux|sdxl|kolors|midjourney)",
            Pattern.CASE_INSENSITIVE);
    private static final String REMOTE_DISCOVERY = "remote-models";
    private static final String MANUAL_DISCOVERY = "manual";

    private final ProviderConnectionService connectionService;
    private final ProviderCredentialAccess credentialAccess;
    private final ProviderCatalogService catalogService;
    private final ApiInputTypeService apiTypes;
    private final OutboundUrlPolicy outboundUrlPolicy;
    private final ConfigService configService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired
    public ProviderModelDescriptorService(
            ProviderConnectionService connectionService,
            ProviderCredentialAccess credentialAccess,
            ProviderCatalogService catalogService,
            ApiInputTypeService apiTypes,
            OutboundUrlPolicy outboundUrlPolicy,
            ConfigService configService,
            ObjectMapper objectMapper) {
        this(connectionService, credentialAccess, catalogService, apiTypes, outboundUrlPolicy,
                configService, objectMapper, HttpClient.newBuilder()
                        .connectTimeout(CONNECT_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build());
    }

    ProviderModelDescriptorService(
            ProviderConnectionService connectionService,
            ProviderCredentialAccess credentialAccess,
            ProviderCatalogService catalogService,
            ApiInputTypeService apiTypes,
            OutboundUrlPolicy outboundUrlPolicy,
            ConfigService configService,
            ObjectMapper objectMapper,
            HttpClient httpClient) {
        this.connectionService = connectionService;
        this.credentialAccess = credentialAccess;
        this.catalogService = catalogService;
        this.apiTypes = apiTypes;
        this.outboundUrlPolicy = outboundUrlPolicy;
        this.configService = configService;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    public Map<String, Object> scopedModelCatalog(String userId, String workspaceId) {
        Map<String, Object> models = new LinkedHashMap<>();
        Map<String, Object> providers = new LinkedHashMap<>();
        if (userId == null || userId.isBlank()) {
            return catalog(models, providers, "");
        }
        String revision = configRevision(userId, workspaceId);

        Set<String> seen = new HashSet<>();
        for (ProviderConnection connection : connectionService.listVisibleEntities()) {
            if (connection.getId() == null
                    || !connection.isEnabled()
                    || !ProviderConnection.STATUS_READY.equals(connection.getStatus())
                    || !seen.add(connection.getId().toString())) {
                continue;
            }
            CatalogEntry entry = inspect(connection, userId, workspaceId, revision);
            String key = connection.getId().toString();
            models.put(key, entry.modelNames());
            providers.put(key, entry.provider());
        }
        return catalog(models, providers, revision);
    }

    private static Map<String, Object> catalog(Map<String, Object> models,
                                               Map<String, Object> providers,
                                               String revision) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("models", models);
        body.put("providers", providers);
        body.put("configRevision", revision);
        return body;
    }

    private CatalogEntry inspect(ProviderConnection connection, String userId,
                                 String workspaceId, String revision) {
        Map<String, Object> provider = providerView(connection, revision);
        try {
            List<String> ids;
            if (MANUAL_DISCOVERY.equals(connection.getModelDiscovery())) {
                ids = readManualModels(connection);
                if (ids.isEmpty()) {
                    throw new CatalogRejected(REASON_CATALOG);
                }
            } else {
                ids = fetchRemoteModels(connection, userId, workspaceId);
            }
            List<Map<String, Object>> models = ids.stream()
                    .map(id -> modelView(id))
                    .toList();
            provider.put("status", READY);
            provider.put("reasonCode", null);
            provider.put("models", models);
            provider.put("verifiedAt", Instant.now().toString());
            return new CatalogEntry(ids, provider);
        } catch (CatalogRejected rejected) {
            return failure(provider, connection, rejected.status, rejected.reason);
        } catch (CatalogInterrupted interrupted) {
            Thread.currentThread().interrupt();
            return failure(provider, connection, UNREACHABLE, REASON_UNREACHABLE);
        } catch (RuntimeException failure) {
            logger.warn("Provider model catalog failed provider={} connectionId={} errorType={}",
                    connection.getProviderId(), connection.getId(), failure.getClass().getSimpleName());
            return failure(provider, connection, UNREACHABLE, REASON_UNREACHABLE);
        }
    }

    private CatalogEntry failure(Map<String, Object> provider, ProviderConnection connection,
                                 String status, String reason) {
        logger.warn("Provider model catalog rejected provider={} connectionId={} status={} reason={}",
                connection.getProviderId(), connection.getId(), status, reason);
        provider.put("status", status);
        provider.put("reasonCode", reason);
        provider.put("models", List.of());
        provider.put("verifiedAt", null);
        return new CatalogEntry(List.of(), provider);
    }

    private Map<String, Object> providerView(ProviderConnection connection, String revision) {
        Map<String, Object> provider = new LinkedHashMap<>();
        provider.put("connectionId", connection.getId().toString());
        provider.put("connectionKey", connection.getConnectionKey());
        provider.put("providerId", connection.getProviderId());
        provider.put("apiTypeId", connection.getApiTypeId());
        provider.put("apiTypeVersion", connection.getApiTypeVersion());
        String operation = "chat";
        try {
            operation = apiTypes.operation(connection.getApiTypeId(), connection.getApiTypeVersion());
        } catch (RuntimeException unknownType) {
            logger.warn("Provider model catalog unknown API Type connectionId={}", connection.getId());
        }
        provider.put("operation", operation);
        provider.put("scope", connection.getOwnerType());
        provider.put("displayName", displayName(connection.getProviderId()));
        provider.put("connectionRevision", connection.getRevision());
        provider.put("configRevision", revision);
        return provider;
    }

    private String displayName(String providerId) {
        try {
            return catalogService.require(providerId).path("displayName").asText(providerId);
        } catch (RuntimeException missingProvider) {
            return providerId;
        }
    }

    private List<String> readManualModels(ProviderConnection connection) {
        String raw = connection.getManualModels();
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            List<String> models = objectMapper.readValue(
                    raw, new TypeReference<List<String>>() { });
            return models == null ? List.of()
                    : models.stream()
                            .filter(model -> model != null && !model.isBlank())
                            .toList();
        } catch (IOException invalid) {
            throw new CatalogRejected(REASON_CATALOG);
        }
    }

    private List<String> fetchRemoteModels(ProviderConnection connection,
                                           String userId, String workspaceId) {
        String baseUrl = connection.getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new CatalogRejected(REASON_UNREACHABLE);
        }
        String discoveryUrl = REMOTE_DISCOVERY.equals(connection.getModelDiscovery())
                && connection.getModelDiscoveryUrl() != null
                ? connection.getModelDiscoveryUrl()
                : baseUrl.replaceAll("/+$", "") + "/models";
        URI baseUri = outboundUrlPolicy.requireSafe(baseUrl, "Base URL", false);
        URI discoveryUri = outboundUrlPolicy.requireSafe(
                discoveryUrl, "modelDiscoveryUrl", false);

        boolean sameOrigin = outboundUrlPolicy.isSameOrigin(baseUri, discoveryUri);
        String apiKey = null;
        if (sameOrigin) {
            try {
                apiKey = credential(connection, userId, workspaceId);
            } catch (RuntimeException denied) {
                throw new CatalogRejected(REASON_CREDENTIALS);
            }
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(discoveryUri)
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        if (apiKey != null) {
            request.header("Authorization", "Bearer " + apiKey);
        }
        try {
            HttpResponse<InputStream> response = httpClient.send(
                    request.build(), HttpResponse.BodyHandlers.ofInputStream());
            byte[] body = readBounded(response.body());
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                throw new CatalogRejected(apiKey == null ? REASON_UNREACHABLE : REASON_CREDENTIALS);
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new CatalogRejected(REASON_UNREACHABLE);
            }
            JsonNode data = objectMapper.readTree(body).path("data");
            if (!data.isArray()) {
                throw new CatalogRejected(REASON_CATALOG);
            }
            List<String> ids = new ArrayList<>(data.size());
            for (JsonNode item : data) {
                String id = item.path("id").asText("");
                if (id.isBlank()) {
                    throw new CatalogRejected(REASON_CATALOG);
                }
                ids.add(id);
            }
            return List.copyOf(ids);
        } catch (CatalogRejected rejected) {
            throw rejected;
        } catch (InterruptedException interrupted) {
            throw new CatalogInterrupted(interrupted);
        } catch (IOException failure) {
            throw new CatalogRejected(REASON_UNREACHABLE);
        }
    }

    private String credential(ProviderConnection connection, String userId, String workspaceId) {
        if (connection.getCredentialId() == null) {
            if (catalogService.requiresCredential(connection.getProviderId())) {
                throw new CatalogRejected(REASON_CREDENTIALS);
            }
            return null;
        }
        if (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())) {
            return credentialAccess.decryptForDelivery(connection.getCredentialId());
        }
        return credentialAccess.decryptForUse(connection.getCredentialId(), userId, workspaceId);
    }

    private static byte[] readBounded(InputStream input) throws IOException {
        try (InputStream stream = input) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stream.read(buffer)) > 0) {
                if (output.size() + read > MAX_CATALOG_BYTES) {
                    throw new IOException("Provider catalog response is too large");
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private Map<String, Object> modelView(String id) {
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("chat", !NON_CHAT_MODEL.matcher(id).find());
        capabilities.put("image", IMAGE_MODEL.matcher(id).find());
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("name", id);
        model.put("capabilities", capabilities);
        return model;
    }

    private String configRevision(String userId, String workspaceId) {
        try {
            UUID user = UUID.fromString(userId);
            UUID workspace = workspaceId == null || workspaceId.isBlank()
                    ? null : UUID.fromString(workspaceId);
            return configService.effective(
                    ConfigService.MODEL_CONFIG_DOMAIN, user, workspace).revision();
        } catch (RuntimeException unavailable) {
            logger.warn("Model catalog config revision unavailable errorType={}",
                    unavailable.getClass().getSimpleName());
            return "";
        }
    }

    private record CatalogEntry(List<String> modelNames, Map<String, Object> provider) {
    }

    private static final class CatalogRejected extends RuntimeException {
        private final String status;
        private final String reason;

        private CatalogRejected(String reason) {
            super(reason);
            this.status = REASON_CREDENTIALS.equals(reason)
                    ? INVALID_CREDENTIALS
                    : REASON_CATALOG.equals(reason) ? INVALID_RESPONSE : UNREACHABLE;
            this.reason = reason;
        }
    }

    private static final class CatalogInterrupted extends RuntimeException {
        private CatalogInterrupted(InterruptedException cause) {
            super(cause);
        }
    }
}
