package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.context.service.ContextTemplateService;
import com.cc01cc.p.xihe.cp.mcp.McpProxyCatalogService;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Extracted helpers. */
final class ConfigControllerSupport {
    private static final Logger logger = LoggerFactory.getLogger(ConfigController.class);
    private final ConfigController owner;
    private final ConfigService configService;
    private final WorkspaceService workspaceService;
    private final ObjectMapper objectMapper;
    private final McpProxyCatalogService mcpProxyCatalogService;
    private final ContextTemplateService contextTemplateService;

    ConfigControllerSupport(ConfigController owner, ConfigService configService,
                            WorkspaceService workspaceService, ObjectMapper objectMapper,
                            McpProxyCatalogService mcpProxyCatalogService,
                            ContextTemplateService contextTemplateService) {
        this.owner = owner;
        this.configService = configService;
        this.workspaceService = workspaceService;
        this.objectMapper = objectMapper;
        this.mcpProxyCatalogService = mcpProxyCatalogService;
        this.contextTemplateService = contextTemplateService;
    }
    static String currentWorkspaceId(String headerWorkspaceId, String queryWorkspaceId) {
        String explicit = headerWorkspaceId != null && !headerWorkspaceId.isBlank()
                ? headerWorkspaceId
                : queryWorkspaceId;
        TenantContext.requireWorkspaceMatches(explicit);
        String normalized = TenantContext.normalizeWorkspaceId(explicit);
        return normalized != null ? normalized : TenantContext.getWorkspaceId();
    }
    String requireWorkspaceConfigPath(String pathWorkspaceId) {
        String wsId = TenantContext.normalizeWorkspaceId(pathWorkspaceId);
        if (wsId == null) {
            return null;
        }
        String userId = TenantContext.getUserId();
        if (userId == null) {
            return null;
        }
        workspaceService.requireAccessibleWorkspace(wsId, userId);
        return wsId;
    }
    ResponseEntity<Map<String, Object>> requireWorkspaceConfigWriter(String wsId) {
        String role = TenantContext.getWorkspaceRole();
        if (role != null && WorkspaceWriteGuard.allows(role, WorkspaceWriteGuard.Requirement.READ)
                && !WorkspaceWriteGuard.allows(role, WorkspaceWriteGuard.Requirement.WRITE)
                && !WorkspaceWriteGuard.atomsFor(role).isEmpty()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "WORKSPACE_READ_ONLY",
                    "Viewer cannot modify this workspace");
        }
        if (!owner.holdsWorkspaceAtom("h1", ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT, wsId)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Workspace configuration is not writable by this member");
        }
        return null;
    }
    ResponseEntity<Map<String, Object>> readConfigView(
            String domain, String layer, boolean includeMeta, String wsId) {
        if (!ConfigService.DOMAINS.contains(domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_DOMAIN", "Unknown config domain");
        }
        if ("context-templates".equals(domain) && layer == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Context templates require an explicit config layer");
        }
        if (!owner.canReadInstanceContent()) {
            boolean instanceTemplateRead = "instance".equals(layer)
                    && ConfigService.MODEL_CONFIG_DOMAIN.equals(domain);
            if ("instance".equals(layer) && !ConfigService.isExplicitOnlyDomain(domain) && !instanceTemplateRead) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.FORBIDDEN, "FORBIDDEN", "Instance config is not readable by this user");
            }
            if (layer != null && !ConfigService.isLayerReadable(layer, domain)) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.FORBIDDEN, "FORBIDDEN", "Configuration layer is not readable");
            }
            if (layer == null && !ConfigService.isReadableByNonAdmin(domain)) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.FORBIDDEN, "FORBIDDEN", "Configuration domain is not readable");
            }
        }
        UUID userId = ConfigController.currentUserId();
        if ("agent-config".equals(domain) && layer != null && !owner.canReadInstanceContent()
                && !ConfigService.isLayerReadable(layer, domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Instance Agent templates are not readable by this user");
        }
        if ("context-templates".equals(domain) && "instance".equals(layer) && !owner.canReadInstanceContent()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Instance Context templates are not readable by this user");
        }
        UUID workspaceId = null;
        if (wsId != null && !wsId.isBlank()) {
            if (userId == null) {
                return ProblemDetailsHandler.workspaceContextRequired();
            }
            workspaceService.requireAccessibleWorkspace(wsId, userId.toString());
            workspaceId = ConfigController.parseUuid(wsId);
        }
        Map<String, String> raw;
        try {
            raw = layer != null
                    ? readLayer(domain, layer, userId, workspaceId)
                    : configService.resolveDomainWithReadFaceDefaults(domain, userId, workspaceId);
        } catch (ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Configuration layer is not readable");
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
        if (raw == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Configuration layer is not readable");
        }
        raw = new LinkedHashMap<>(raw);
        if (ConfigPolicy.AGENT_CONFIG_DOMAIN.equals(domain)) {
            raw.keySet().removeAll(ConfigJsoncIo.RETIRED_AGENT_TEMPLATE_KEYS);
        }
        if (!owner.canReadInstanceContent()) {
            raw = filterNonAdminEntries(domain, raw);
            if (ConfigService.MODEL_CONFIG_DOMAIN.equals(domain)) {
                raw.keySet().retainAll(ConfigService.TEMPLATE_KEYS);
            }
        }
        Map<String, Object> shaped = new LinkedHashMap<>();
        boolean hideAll = !owner.canReadInstanceContent() && ConfigController.ADMIN_ONLY_READ_DOMAINS.contains(domain);
        for (Map.Entry<String, String> e : raw.entrySet()) {
            if (hideAll) {
                shaped.put(e.getKey(), "****");
            } else {
                shaped.put(e.getKey(), owner.maskIfNotAdmin(e.getKey(), e.getValue()));
            }
        }
        if (includeMeta) {
            Map<String, String> envOverridden = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : configService.envOverridden(domain).entrySet()) {
                if (!owner.canReadInstanceContent() && (!ConfigService.isReadableByNonAdmin(domain)
                        || ConfigService.isInstanceOnlyKey(domain, e.getKey()))) {
                    continue;
                }
                envOverridden.put(e.getKey(), hideAll ? "****" : owner.maskIfNotAdmin(e.getKey(), e.getValue()));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("domain", domain);
            body.put("entries", shaped);
            body.put("envOverridden", envOverridden);
            return ResponseEntity.ok(body);
        }
        return ResponseEntity.ok(shaped);
    }
    static Map<String, String> filterNonAdminEntries(String domain, Map<String, String> entries) {
        Map<String, String> filtered = new LinkedHashMap<>();
        if (!ConfigService.isReadableByNonAdmin(domain)) {
            return filtered;
        }
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            if (!ConfigService.isInstanceOnlyKey(domain, entry.getKey())) {
                filtered.put(entry.getKey(), entry.getValue());
            }
        }
        return filtered;
    }
    ResponseEntity<Map<String, Object>> readConfigMeta(
            String domain, String layer, String wsId) {
        if (!ConfigService.UI_DOMAINS.contains(domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_DOMAIN", "Config domain has no UI metadata");
        }
        if (!Set.of("instance", "user", "workspace-default", "workspace").contains(layer)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_LAYER", "Unknown config layer");
        }
        if ("instance".equals(layer) && !owner.canReadInstanceContent()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Instance config metadata is not readable by this user");
        }
        if (!"instance".equals(layer) && !ConfigService.isLayerReadable(layer, domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Configuration layer is not readable");
        }
        UUID userId = ConfigController.currentUserId();
        UUID workspaceId = null;
        if ("user".equals(layer) && userId == null) {
            return ProblemDetailsHandler.missingPrincipal("User context is required");
        }
        if ("workspace".equals(layer)) {
            if (wsId == null || wsId.isBlank()) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.BAD_REQUEST, "INVALID_LAYER_CONTEXT", "Workspace context is required");
            }
            if (userId == null) {
                return ProblemDetailsHandler.missingPrincipal("User context is required");
            }
            workspaceService.requireAccessibleWorkspace(wsId, userId.toString());
            workspaceId = ConfigController.parseUuid(wsId);
        }
        List<ConfigService.ConfigKeyMeta> keys = configService.meta(layer, domain, userId, workspaceId);
        if (ConfigPolicy.AGENT_CONFIG_DOMAIN.equals(domain)) {
            keys = keys.stream()
                    .filter(key -> !ConfigJsoncIo.RETIRED_AGENT_TEMPLATE_KEYS.contains(key.key()))
                    .toList();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("domain", domain);
        body.put("layer", layer);
        body.put("keys", keys);
        return ResponseEntity.ok(body);
    }
    Map<String, String> readLayer(String domain, String layer, UUID userId, UUID workspaceId) {
        if ("model-config".equals(domain)) {
            return owner.apiRequestTemplates.readLayer(layer, userId, workspaceId);
        }
        if ("context-templates".equals(domain)) {
            if ("user".equals(layer) && userId == null) {
                return null;
            }
            if ("workspace".equals(layer) && workspaceId == null) {
                return null;
            }
            return contextTemplateService.readLayer(layer, userId, workspaceId);
        }
        return switch (layer) {
            case "instance" -> configService.layerEntries("instance", domain, null, null);
            case "workspace-default" -> configService.layerEntries("workspace-default", domain, null, null);
            case "user" -> userId == null
                    ? null
                    : configService.layerEntries("user", domain, userId, null);
            case "workspace" -> workspaceId == null
                    ? null
                    : configService.layerEntries("workspace", domain, null, workspaceId);
            default -> throw new ConfigService.ConfigAccessException("Unknown config layer: " + layer);
        };
    }
    Map<String, Object> cleared(String layer, String domain, String key) {
        return cleared(layer, domain, key, "admin", null, null);
    }
    Map<String, Object> cleared(String layer, String domain, String key,
                                        String changedBy, UUID userId, UUID workspaceId) {
        ConfigService.ClearedKey cleared =
                configService.deleteKey(layer, domain, key, changedBy, userId, workspaceId);
        return Map.of("status", "ok",
                "cleared", Map.of("key", cleared.key(), "entries", cleared.entries()));
    }
    Map<String, Object> written(int keys) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "ok");
        response.put("keys", keys);
        return response;
    }
    ResponseEntity<Map<String, Object>> writeLayer(
            String layer, String domain, Map<String, String> body, String changedBy,
        UUID userId, UUID workspaceId, String atomSource) {
        try {
            boolean templateOnlyWrite = ConfigService.allowsTemplateOnlyWrite(layer, domain, body == null ? Map.of() : body);
            if (!ConfigService.isLayerWritable(layer, domain) && !templateOnlyWrite) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.BAD_REQUEST, "DOMAIN_NOT_WORKSPACE_WRITABLE",
                        "Domain is not writable at the " + layer + " layer: " + domain);
            }
            boolean retiredAgentTemplateWrite = body != null && !body.isEmpty()
                    && body.keySet().stream()
                            .allMatch(key -> ConfigJsoncIo.isRetiredAgentTemplateKey(domain, key));
            if (retiredAgentTemplateWrite) {
                throw new CpApiException(HttpStatus.GONE, "AGENT_TEMPLATE_CONFIG_RETIRED",
                        "Agent templates are no longer stored in agent-config; use /api/v1/agent-templates");
            } else if (body != null && !body.isEmpty()
                    && body.keySet().stream()
                            .anyMatch(key -> ConfigJsoncIo.isRetiredAgentTemplateKey(domain, key))) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "UNKNOWN_CONFIG_KEY",
                        "Agent-template keys retired from agent-config cannot be mixed with other keys");
            } else if ("context-templates".equals(domain)) {
                throw new CpApiException(HttpStatus.GONE, "CONTEXT_TEMPLATE_CONFIG_RETIRED",
                        "Context components live on the API request template; there is no separate context-template write face");
            } else {
                configService.putLayer(layer, domain, body, changedBy, userId, workspaceId, atomSource);
            }
            ConfigController.log.info("Config updated: layer={}, domain={}, keys={}", layer, domain, body.size());
            return ResponseEntity.ok(written(body.size()));
        } catch (ConfigService.ConfigOwnershipException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN,
                    "CONFIG_OWNERSHIP_VIOLATION",
                    "Provider credentials belong to provider_connections");
        } catch (ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Configuration write is not allowed: " + e.getMessage());
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Configuration update is invalid: " + e.getMessage());
        }
    }
    ConfigController.StdioSnapshot stdioSnapshot(String wsId) throws Exception {
        Map<String, JsonNode> servers = new LinkedHashMap<>();
        long generation = 0L;
        for (McpProxyCatalogService.StdioConfigView row :
                mcpProxyCatalogService.listEnabledStdioConfigs(wsId)) {
            servers.put(row.name(), row.config());
            if (row.updatedAt() != null) {
                generation = Math.max(generation, row.updatedAt().toEpochMilli());
            }
        }
        String hash = "sha256:" + sha256(objectMapper.writeValueAsString(servers));
        return new ConfigController.StdioSnapshot(generation, hash, servers);
    }
    static String sha256(String value) throws NoSuchAlgorithmException {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }
}
