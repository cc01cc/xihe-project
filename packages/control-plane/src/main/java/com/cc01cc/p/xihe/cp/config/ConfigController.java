package com.cc01cc.p.xihe.cp.config;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.mcp.McpProxyCatalogService;
import com.cc01cc.p.xihe.cp.context.service.ContextTemplateService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;

@RestController
public class ConfigController {
    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;
    private static final Logger log = LoggerFactory.getLogger(ConfigController.class);
    private final ConfigService configService;
    private final WorkspaceService workspaceService;
    private final ObjectMapper objectMapper;
    private final McpProxyCatalogService mcpProxyCatalogService;
    private final com.cc01cc.p.xihe.cp.audit.AuditLogger auditLogger;
    private final ContextTemplateService contextTemplateService;
    private final RequesterAuthority requesterAuthority;
    private final ConfigBundleService configBundleService;
    public ConfigController(ConfigService configService,
                            WorkspaceService workspaceService,
                            ObjectMapper objectMapper,
                            McpProxyCatalogService mcpProxyCatalogService,
                            com.cc01cc.p.xihe.cp.audit.AuditLogger auditLogger,
                            ContextTemplateService contextTemplateService,
                            RequesterAuthority requesterAuthority,
                            ConfigBundleService configBundleService) {
        this.configService = configService;
        this.workspaceService = workspaceService;
        this.objectMapper = objectMapper;
        this.mcpProxyCatalogService = mcpProxyCatalogService;
        this.auditLogger = auditLogger;
        this.contextTemplateService = contextTemplateService;
        this.requesterAuthority = requesterAuthority;
        this.configBundleService = configBundleService;
    }
    private static final Set<String> ADMIN_ONLY_READ_DOMAINS = Set.of("agent-config");
    private boolean canReadInstanceContent() {
        return holdsInstanceAtom(ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT);
    }
    private boolean canViewSecretContent() {
        return holdsInstanceAtom(ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT);
    }
    private boolean holdsInstanceAtom(String actionClass) {
        UUID subject = currentUserId();
        return subject != null && requesterAuthority.holdsActionAtom(subject, actionClass, null);
    }
    private static final String DOOR_I1 = "i1";
    private static final String DOOR_W1 = "w1";
    private static final String DOOR_H1 = "h1";
    private boolean holdsWorkspaceAtom(String gate, String actionClass, String wsId) {
        UUID subject = currentUserId();
        UUID workspaceId = parseUuid(wsId);
        if (subject != null && workspaceId != null
                && requesterAuthority.holdsActionAtom(subject, actionClass, workspaceId)) {
            return true;
        }
        requesterAuthority.logActionAtomDenied(actionClass, subject, workspaceId);
        log.warn("[POLICY] event=action_atom_denied_door door={} atom={} subject={} workspaceId={}",
                gate, actionClass, subject == null ? "-" : subject,
                workspaceId == null ? "-" : workspaceId);
        return false;
    }
    private String maskIfNotAdmin(String key, String value) {
        if (value == null || value.isEmpty() || canViewSecretContent()) {
            return value;
        }
        if (key.toLowerCase().contains("apikey") || key.toLowerCase().contains("secret")) {
            if (value.length() > 8) {
                return value.substring(0, 3) + "****" + value.substring(value.length() - 4);
            }
            return "****";
        }
        return value;
    }
    private static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new ConfigService.ConfigAccessException("Invalid identifier: " + value);
        }
    }
    private static UUID currentUserId() {
        return parseUuid(TenantContext.getUserId());
    }
    private static String currentWorkspaceId(String headerWorkspaceId, String queryWorkspaceId) {
        String explicit = headerWorkspaceId != null && !headerWorkspaceId.isBlank()
                ? headerWorkspaceId
                : queryWorkspaceId;
        TenantContext.requireWorkspaceMatches(explicit);
        String normalized = TenantContext.normalizeWorkspaceId(explicit);
        return normalized != null ? normalized : TenantContext.getWorkspaceId();
    }
    private String requireWorkspaceConfigPath(String pathWorkspaceId) {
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
    private ResponseEntity<Map<String, Object>> requireWorkspaceConfigWriter(String wsId) {
        String role = TenantContext.getWorkspaceRole();
        if (role != null && WorkspaceWriteGuard.allows(role, WorkspaceWriteGuard.Requirement.READ)
                && !WorkspaceWriteGuard.allows(role, WorkspaceWriteGuard.Requirement.WRITE)
                && !WorkspaceWriteGuard.atomsFor(role).isEmpty()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "WORKSPACE_READ_ONLY",
                    "Viewer cannot modify this workspace");
        }
        if (!holdsWorkspaceAtom("h1", ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT, wsId)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Workspace configuration is not writable by this member");
        }
        return null;
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/config/{domain}")
    public ResponseEntity<Map<String, Object>> getConfig(
            @PathVariable String domain,
            @RequestParam(value = "layer", required = false) String layer,
            @RequestParam(value = "includeMeta", defaultValue = "false") boolean includeMeta,
            @RequestParam(value = "workspaceId", required = false) String queryWorkspaceId,
            @RequestHeader(value = "X-Workspace-Id", required = false) String headerWorkspaceId) {
        if (ConfigLayerResolver.LAYER_WORKSPACE.equals(layer)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_LAYER",
                    "Workspace config is scoped to /api/v1/workspaces/{workspaceId}/config/{domain}");
        }
        String wsId = currentWorkspaceId(headerWorkspaceId, queryWorkspaceId);
        return readConfigView(domain, layer, includeMeta, wsId);
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/workspaces/{workspaceId}/config/{domain}")
    public ResponseEntity<Map<String, Object>> getWorkspaceConfig(
            @PathVariable("workspaceId") String pathWorkspaceId,
            @PathVariable String domain,
            @RequestParam(value = "layer", required = false) String layer,
            @RequestParam(value = "includeMeta", defaultValue = "false") boolean includeMeta) {
        String wsId = requireWorkspaceConfigPath(pathWorkspaceId);
        if (wsId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        String effectiveLayer = layer == null || layer.isBlank() || "merged".equals(layer)
                ? null
                : layer;
        if (effectiveLayer != null && !ConfigLayerResolver.LAYER_WORKSPACE.equals(effectiveLayer)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_LAYER",
                    "Workspace-scoped config only accepts layer=workspace or layer=merged");
        }
        return readConfigView(domain, effectiveLayer, includeMeta, wsId);
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/workspaces/{workspaceId}/config/{domain}/meta")
    public ResponseEntity<Map<String, Object>> getWorkspaceConfigMeta(
            @PathVariable("workspaceId") String pathWorkspaceId,
            @PathVariable String domain,
            @RequestParam(value = "layer", required = false) String layer) {
        String wsId = requireWorkspaceConfigPath(pathWorkspaceId);
        if (wsId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        if (layer != null && !layer.isBlank() && !ConfigLayerResolver.LAYER_WORKSPACE.equals(layer)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_LAYER",
                    "Workspace-scoped config only accepts layer=workspace");
        }
        return readConfigMeta(domain, ConfigLayerResolver.LAYER_WORKSPACE, wsId);
    }
    private ResponseEntity<Map<String, Object>> readConfigView(
            String domain, String layer, boolean includeMeta, String wsId) {
        if (!ConfigService.DOMAINS.contains(domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_DOMAIN", "Unknown config domain");
        }
        if ("context-templates".equals(domain) && layer == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Context templates require an explicit config layer");
        }
        if (!canReadInstanceContent()) {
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
        UUID userId = currentUserId();
        if ("agent-config".equals(domain) && layer != null && !canReadInstanceContent()
                && !ConfigService.isLayerReadable(layer, domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Instance Agent templates are not readable by this user");
        }
        if ("context-templates".equals(domain) && "instance".equals(layer) && !canReadInstanceContent()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Instance Context templates are not readable by this user");
        }
        UUID workspaceId = null;
        if (wsId != null && !wsId.isBlank()) {
            if (userId == null) {
                return ProblemDetailsHandler.workspaceContextRequired();
            }
            workspaceService.requireAccessibleWorkspace(wsId, userId.toString());
            workspaceId = parseUuid(wsId);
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
        if (!canReadInstanceContent()) {
            raw = filterNonAdminEntries(domain, raw);
            if (ConfigService.MODEL_CONFIG_DOMAIN.equals(domain)) {
                raw.keySet().retainAll(ConfigService.TEMPLATE_KEYS);
            }
        }
        Map<String, Object> shaped = new LinkedHashMap<>();
        boolean hideAll = !canReadInstanceContent() && ADMIN_ONLY_READ_DOMAINS.contains(domain);
        for (Map.Entry<String, String> e : raw.entrySet()) {
            if (hideAll) {
                shaped.put(e.getKey(), "****");
            } else {
                shaped.put(e.getKey(), maskIfNotAdmin(e.getKey(), e.getValue()));
            }
        }
        if (includeMeta) {
            Map<String, String> envOverridden = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : configService.envOverridden(domain).entrySet()) {
                if (!canReadInstanceContent() && (!ConfigService.isReadableByNonAdmin(domain)
                        || ConfigService.isInstanceOnlyKey(domain, e.getKey()))) {
                    continue;
                }
                envOverridden.put(e.getKey(), hideAll ? "****" : maskIfNotAdmin(e.getKey(), e.getValue()));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("domain", domain);
            body.put("entries", shaped);
            body.put("envOverridden", envOverridden);
            return ResponseEntity.ok(body);
        }
        return ResponseEntity.ok(shaped);
    }
    private static Map<String, String> filterNonAdminEntries(String domain, Map<String, String> entries) {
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
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/config/{domain}/meta")
    public ResponseEntity<Map<String, Object>> getConfigMeta(
            @PathVariable String domain,
            @RequestParam("layer") String layer,
            @RequestParam(value = "workspaceId", required = false) String queryWorkspaceId,
            @RequestHeader(value = "X-Workspace-Id", required = false) String headerWorkspaceId) {
        if (ConfigLayerResolver.LAYER_WORKSPACE.equals(layer)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_LAYER",
                    "Workspace config metadata is scoped to "
                            + "/api/v1/workspaces/{workspaceId}/config/{domain}/meta");
        }
        return readConfigMeta(
                domain, layer, currentWorkspaceId(headerWorkspaceId, queryWorkspaceId));
    }
    private ResponseEntity<Map<String, Object>> readConfigMeta(
            String domain, String layer, String wsId) {
        if (!ConfigService.UI_DOMAINS.contains(domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_DOMAIN", "Config domain has no UI metadata");
        }
        if (!Set.of("instance", "user", "workspace-default", "workspace").contains(layer)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_LAYER", "Unknown config layer");
        }
        if ("instance".equals(layer) && !canReadInstanceContent()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Instance config metadata is not readable by this user");
        }
        if (!"instance".equals(layer) && !ConfigService.isLayerReadable(layer, domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Configuration layer is not readable");
        }
        UUID userId = currentUserId();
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
            workspaceId = parseUuid(wsId);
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
    private Map<String, String> readLayer(String domain, String layer, UUID userId, UUID workspaceId) {
        if ("model-config".equals(domain)) {
            return apiRequestTemplates.readLayer(layer, userId, workspaceId);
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
    @PreAuthorize("@requesterAuthority.holdsActionAtom('WRITE_INSTANCE_CONTENT')")
    @PutMapping("/api/v1/config/instance/{domain}")
    public ResponseEntity<Map<String, Object>> putInstanceConfig(
            @PathVariable String domain,
            @RequestBody Map<String, String> body) {
        return writeLayer("instance", domain, body, "admin", null, null, DOOR_I1);
    }
    @PreAuthorize("@requesterAuthority.holdsActionAtom('WRITE_INSTANCE_CONTENT')")
    @DeleteMapping("/api/v1/config/instance/{domain}/{key}")
    public ResponseEntity<Map<String, Object>> deleteInstanceConfig(
            @PathVariable String domain,
            @PathVariable String key) {
        if (!ConfigService.DOMAINS.contains(domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_DOMAIN", "Unknown config domain");
        }
        if (key == null || key.isBlank()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Config key is required");
        }
        if (configService.envOverriddenKeys(domain).contains(key)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.CONFLICT, "CONFIG_ENV_LOCKED", "Env-locked config key cannot be deleted");
        }
        try {
            return ResponseEntity.ok(cleared("instance", domain, key));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Configuration delete is not allowed");
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        }
    }
    @PreAuthorize("@requesterAuthority.holdsActionAtom('MANAGE_WORKSPACE_DEFAULT_CONFIG')")
    @PutMapping("/api/v1/config/workspace-default/{domain}")
    public ResponseEntity<Map<String, Object>> putWorkspaceDefaultConfig(
            @PathVariable String domain,
            @RequestBody Map<String, String> body) {
        return writeLayer("workspace-default", domain, body, "admin", null, null, DOOR_W1);
    }
    private Map<String, Object> cleared(String layer, String domain, String key) {
        return cleared(layer, domain, key, "admin", null, null);
    }
    private Map<String, Object> cleared(String layer, String domain, String key,
                                        String changedBy, UUID userId, UUID workspaceId) {
        ConfigService.ClearedKey cleared =
                configService.deleteKey(layer, domain, key, changedBy, userId, workspaceId);
        return Map.of("status", "ok",
                "cleared", Map.of("key", cleared.key(), "entries", cleared.entries()));
    }
    @PreAuthorize("@requesterAuthority.holdsActionAtom('MANAGE_WORKSPACE_DEFAULT_CONFIG')")
    @DeleteMapping("/api/v1/config/workspace-default/{domain}/{key}")
    public ResponseEntity<Map<String, Object>> deleteWorkspaceDefaultConfig(
            @PathVariable String domain,
            @PathVariable String key) {
        if (!ConfigService.DOMAINS.contains(domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_DOMAIN", "Unknown config domain");
        }
        if (key == null || key.isBlank()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Config key is required");
        }
        if (configService.envOverriddenKeys(domain).contains(key)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.CONFLICT, "CONFIG_ENV_LOCKED", "Env-locked config key cannot be deleted");
        }
        try {
            return ResponseEntity.ok(cleared("workspace-default", domain, key));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Configuration delete is not allowed");
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        }
    }
    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/v1/config/user/{domain}")
    public ResponseEntity<Map<String, Object>> putUserConfig(
            @PathVariable String domain,
            @RequestBody Map<String, String> body) {
        UUID userId = currentUserId();
        if (userId == null) {
            return ProblemDetailsHandler.missingPrincipal("User context is required");
        }
        return writeLayer("user", domain, body, "user", userId, null, null);
    }
    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/v1/workspaces/{workspaceId}/config/{domain}")
    public ResponseEntity<Map<String, Object>> putWorkspaceConfig(
            @PathVariable("workspaceId") String pathWorkspaceId,
            @PathVariable String domain,
            @RequestBody Map<String, String> body) {
        String wsId = requireWorkspaceConfigPath(pathWorkspaceId);
        if (wsId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        ResponseEntity<Map<String, Object>> denied = requireWorkspaceConfigWriter(wsId);
        if (denied != null) {
            return denied;
        }
        return writeLayer("workspace", domain, body, "user", null, parseUuid(wsId), DOOR_H1);
    }
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/api/v1/workspaces/{workspaceId}/config/{domain}/{key}")
    public ResponseEntity<Map<String, Object>> deleteWorkspaceConfig(
            @PathVariable("workspaceId") String pathWorkspaceId,
            @PathVariable String domain,
            @PathVariable String key) {
        String wsId = requireWorkspaceConfigPath(pathWorkspaceId);
        if (wsId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        ResponseEntity<Map<String, Object>> denied = requireWorkspaceConfigWriter(wsId);
        if (denied != null) {
            return denied;
        }
        if (!ConfigService.DOMAINS.contains(domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_DOMAIN", "Unknown config domain");
        }
        if (key == null || key.isBlank()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Config key is required");
        }
        if (configService.envOverriddenKeys(domain).contains(key)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.CONFLICT, "CONFIG_ENV_LOCKED",
                    "Env-locked config key cannot be deleted");
        }
        try {
            return ResponseEntity.ok(cleared("workspace", domain, key,
                    "user", null, parseUuid(wsId)));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Configuration delete is not allowed");
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        }
    }
    private Map<String, Object> written(int keys) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "ok");
        response.put("keys", keys);
        return response;
    }
    private ResponseEntity<Map<String, Object>> writeLayer(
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
            log.info("Config updated: layer={}, domain={}, keys={}", layer, domain, body.size());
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
    @PreAuthorize("@requesterAuthority.holdsActionAtom('WRITE_INSTANCE_CONTENT')")
    @PostMapping("/api/v1/config/import")
    public ResponseEntity<Map<String, Object>> importConfig(
            @RequestParam(value = "layer", defaultValue = "instance") String layer,
            @RequestBody String jsoncContent) {
        if (!"instance".equals(layer)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Only the instance layer can be imported");
        }
        if (jsoncContent.length() > 1_048_576) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Import content exceeds the size limit");
        }
        try {
            UUID actorId = currentUserId();
            if (actorId == null) {
                return ProblemDetailsHandler.missingPrincipal("User context is required");
            }
            ConfigService.ImportReport report = configService.importJsonc(
                    jsoncContent, "instance", null, null, actorId.toString());
            log.info("Config imported via POST body ({} chars)", jsoncContent.length());
            return ResponseEntity.ok(Map.of(
                "status", "ok",
                "imported", report.imported(),
                "skipped", report.skipped(),
                "warnings", report.warnings()));
        } catch (ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Configuration import is not allowed");
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Configuration import is invalid");
        }
    }
    @PreAuthorize("hasAuthority('cap:instance:admin')")
    @GetMapping("/api/v1/config/export")
    public ResponseEntity<?> exportConfig(
            @RequestParam(value = "layer", defaultValue = "instance") String layer,
            @RequestParam(value = "includeSecrets", defaultValue = "true") boolean includeSecrets) {
        if (!"instance".equals(layer)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Only the instance layer can be exported");
        }
        String jsonc = configService.exportJsonc("instance", null, null, includeSecrets);
        auditLogger.recordConfigExport(
            TenantContext.getUserId(), "instance", includeSecrets,
            configService.countProviderConnections());
        return ResponseEntity.ok()
            .header("Content-Type", "application/json")
            .header("Cache-Control", "no-store")
            .body(jsonc);
    }
    @PreAuthorize("hasAuthority('cap:instance:admin')")
    @GetMapping("/api/v1/config/bundle/export")
    public ResponseEntity<byte[]> exportConfigBundle(
            @RequestParam(value = "layer", defaultValue = "instance") String layer,
            @RequestParam(value = "includeSecrets", defaultValue = "true") boolean includeSecrets) {
        if (!"instance".equals(layer)) {
            throw new CpApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Only the instance layer can be exported");
        }
        byte[] bundle = configBundleService.exportBundle(includeSecrets);
        auditLogger.recordConfigExport(
            TenantContext.getUserId(), "instance", includeSecrets,
            configService.countProviderConnections());
        return ResponseEntity.ok()
            .header("Content-Type", "application/zip")
            .header("Content-Disposition", "attachment; filename=\"xihe-config-bundle.zip\"")
            .header("Cache-Control", "no-store")
            .body(bundle);
    }
    @PreAuthorize("@requesterAuthority.holdsActionAtom('WRITE_INSTANCE_CONTENT')")
    @PostMapping(path = "/api/v1/config/bundle/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> importConfigBundle(
            @RequestParam("file") MultipartFile file) {
        UUID actorId = currentUserId();
        if (actorId == null) {
            return ProblemDetailsHandler.missingPrincipal("User context is required");
        }
        byte[] bundle;
        try {
            bundle = file.getBytes();
        } catch (java.io.IOException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_BUNDLE", "Bundle upload could not be read");
        }
        try {
            ConfigService.ImportReport report = configBundleService.importBundle(bundle, actorId);
            log.info("Config bundle imported: {} bytes ({} chars of config payload)",
                    bundle.length, report.imported());
            return ResponseEntity.ok(Map.of(
                "status", "ok",
                "imported", report.imported(),
                "skipped", report.skipped(),
                "warnings", report.warnings()));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @GetMapping("/internal/v1/config/effective/{domain}")
    public ResponseEntity<Map<String, Object>> getEffectiveConfig(
            @PathVariable String domain,
            @RequestParam(value = "userId", required = false) String queryUserId,
            @RequestParam(value = "workspaceId", required = false) String queryWorkspaceId) {
        if (!ConfigService.DOMAINS.contains(domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_DOMAIN", "Unknown config domain");
        }
        if (queryUserId != null && !queryUserId.isBlank()
                && queryWorkspaceId != null && !queryWorkspaceId.isBlank()) {
            try {
                if (!workspaceService.isWorkspaceMember(queryWorkspaceId.trim(), queryUserId.trim())) {
                    return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN,
                            "WORKSPACE_FORBIDDEN", "User is not a member of this workspace");
                }
            } catch (IllegalArgumentException e) {
                log.debug("Skipping D9 membership check on malformed id: {}", e.getMessage());
            }
        }
        ConfigService.EffectiveConfig effective;
        try {
            effective = configService.effective(
                    domain, parseUuid(queryUserId), parseUuid(queryWorkspaceId));
        } catch (ConfigService.ConfigAccessException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Invalid config context");
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("domain", effective.domain());
        response.put("revision", effective.revision());
        response.put("source", effective.source());
        response.put("entries", effective.entries());
        return ResponseEntity.ok(response);
    }
    @GetMapping("/internal/v1/workspaces/{workspaceId}/stdio-servers")
    public ResponseEntity<Map<String, Object>> getInternalStdioServers(
            @PathVariable("workspaceId") String wsId) {
        workspaceService.requireActiveWorkspace(wsId);
        try {
            StdioSnapshot snapshot = stdioSnapshot(wsId);
            List<Map<String, Object>> servers = new ArrayList<>();
            for (Map.Entry<String, JsonNode> entry : snapshot.servers().entrySet()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", entry.getKey());
                item.put("config", objectMapper.convertValue(entry.getValue(), Object.class));
                servers.add(item);
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("generation", snapshot.generation());
            response.put("hash", snapshot.hash());
            response.put("servers", servers);
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("Failed to build stdio server view for workspace {}", wsId, e);
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.INTERNAL_SERVER_ERROR, "INVALID_MCP_CONFIG", "Persisted MCP configuration is invalid");
        }
    }
    private record StdioSnapshot(long generation, String hash, Map<String, JsonNode> servers) {}
    private StdioSnapshot stdioSnapshot(String wsId) throws Exception {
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
        return new StdioSnapshot(generation, hash, servers);
    }
    private static String sha256(String value) throws NoSuchAlgorithmException {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }
}
