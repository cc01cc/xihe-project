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
import java.util.ArrayList;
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
    com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;
    static final Logger log = LoggerFactory.getLogger(ConfigController.class);
    private final ConfigService configService;
    private ConfigControllerSupport support;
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
        this.support = new ConfigControllerSupport(
                this,
                configService,
                workspaceService,
                objectMapper,
                mcpProxyCatalogService,
                contextTemplateService);
        this.workspaceService = workspaceService;
        this.objectMapper = objectMapper;
        this.mcpProxyCatalogService = mcpProxyCatalogService;
        this.auditLogger = auditLogger;
        this.contextTemplateService = contextTemplateService;
        this.requesterAuthority = requesterAuthority;
        this.configBundleService = configBundleService;
    }
    static final Set<String> ADMIN_ONLY_READ_DOMAINS = Set.of("agent-config");
    boolean canReadInstanceContent() {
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
    boolean holdsWorkspaceAtom(String gate, String actionClass, String wsId) {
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
    String maskIfNotAdmin(String key, String value) {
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
    static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new ConfigService.ConfigAccessException("Invalid identifier: " + value);
        }
    }
    static UUID currentUserId() {
        return parseUuid(TenantContext.getUserId());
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
        String wsId = ConfigControllerSupport.currentWorkspaceId(headerWorkspaceId, queryWorkspaceId);
        return support.readConfigView(domain, layer, includeMeta, wsId);
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/workspaces/{workspaceId}/config/{domain}")
    public ResponseEntity<Map<String, Object>> getWorkspaceConfig(
            @PathVariable("workspaceId") String pathWorkspaceId,
            @PathVariable String domain,
            @RequestParam(value = "layer", required = false) String layer,
            @RequestParam(value = "includeMeta", defaultValue = "false") boolean includeMeta) {
        String wsId = support.requireWorkspaceConfigPath(pathWorkspaceId);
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
        return support.readConfigView(domain, effectiveLayer, includeMeta, wsId);
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/workspaces/{workspaceId}/config/{domain}/meta")
    public ResponseEntity<Map<String, Object>> getWorkspaceConfigMeta(
            @PathVariable("workspaceId") String pathWorkspaceId,
            @PathVariable String domain,
            @RequestParam(value = "layer", required = false) String layer) {
        String wsId = support.requireWorkspaceConfigPath(pathWorkspaceId);
        if (wsId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        if (layer != null && !layer.isBlank() && !ConfigLayerResolver.LAYER_WORKSPACE.equals(layer)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_LAYER",
                    "Workspace-scoped config only accepts layer=workspace");
        }
        return support.readConfigMeta(domain, ConfigLayerResolver.LAYER_WORKSPACE, wsId);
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
        return support.readConfigMeta(
                domain, layer, ConfigControllerSupport.currentWorkspaceId(headerWorkspaceId, queryWorkspaceId));
    }
    @PreAuthorize("@requesterAuthority.holdsActionAtom('WRITE_INSTANCE_CONTENT')")
    @PutMapping("/api/v1/config/instance/{domain}")
    public ResponseEntity<Map<String, Object>> putInstanceConfig(
            @PathVariable String domain,
            @RequestBody Map<String, String> body) {
        return support.writeLayer("instance", domain, body, "admin", null, null, DOOR_I1);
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
            return ResponseEntity.ok(support.cleared("instance", domain, key));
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
        return support.writeLayer("workspace-default", domain, body, "admin", null, null, DOOR_W1);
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
            return ResponseEntity.ok(support.cleared("workspace-default", domain, key));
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
        return support.writeLayer("user", domain, body, "user", userId, null, null);
    }
    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/v1/workspaces/{workspaceId}/config/{domain}")
    public ResponseEntity<Map<String, Object>> putWorkspaceConfig(
            @PathVariable("workspaceId") String pathWorkspaceId,
            @PathVariable String domain,
            @RequestBody Map<String, String> body) {
        String wsId = support.requireWorkspaceConfigPath(pathWorkspaceId);
        if (wsId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        ResponseEntity<Map<String, Object>> denied = support.requireWorkspaceConfigWriter(wsId);
        if (denied != null) {
            return denied;
        }
        return support.writeLayer("workspace", domain, body, "user", null, parseUuid(wsId), DOOR_H1);
    }
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/api/v1/workspaces/{workspaceId}/config/{domain}/{key}")
    public ResponseEntity<Map<String, Object>> deleteWorkspaceConfig(
            @PathVariable("workspaceId") String pathWorkspaceId,
            @PathVariable String domain,
            @PathVariable String key) {
        String wsId = support.requireWorkspaceConfigPath(pathWorkspaceId);
        if (wsId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        ResponseEntity<Map<String, Object>> denied = support.requireWorkspaceConfigWriter(wsId);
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
            return ResponseEntity.ok(support.cleared("workspace", domain, key,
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
            StdioSnapshot snapshot = support.stdioSnapshot(wsId);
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
    record StdioSnapshot(long generation, String hash, Map<String, JsonNode> servers) {}
}
