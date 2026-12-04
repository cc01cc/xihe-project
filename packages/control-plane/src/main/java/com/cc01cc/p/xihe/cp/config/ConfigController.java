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
import com.cc01cc.p.xihe.cp.service.AgentTemplateService;
import com.cc01cc.p.xihe.cp.service.ContextTemplateService;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;

/**
 * PLAN-0307: config management surface (UI) + effective endpoint (execution
 * modules). Layers are visible here only; Agent/Runtime consume the merged
 * effective view (decision #19).
 */
@RestController
public class ConfigController {

    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService apiRequestTemplates;

    private static final Logger log = LoggerFactory.getLogger(ConfigController.class);

    private final ConfigService configService;
    private final WorkspaceService workspaceService;
    private final ObjectMapper objectMapper;
    private final McpProxyCatalogService mcpProxyCatalogService;
    private final com.cc01cc.p.xihe.cp.audit.AuditLogger auditLogger;
    private final AgentTemplateService agentTemplateService;
    private final ContextTemplateService contextTemplateService;
    private final RequesterAuthority requesterAuthority;
    private final ConfigBundleService configBundleService;

    public ConfigController(ConfigService configService,
                            WorkspaceService workspaceService,
                            ObjectMapper objectMapper,
                            McpProxyCatalogService mcpProxyCatalogService,
                            com.cc01cc.p.xihe.cp.audit.AuditLogger auditLogger,
                            AgentTemplateService agentTemplateService,
                            ContextTemplateService contextTemplateService,
                            RequesterAuthority requesterAuthority,
                            ConfigBundleService configBundleService) {
        this.configService = configService;
        this.workspaceService = workspaceService;
        this.objectMapper = objectMapper;
        this.mcpProxyCatalogService = mcpProxyCatalogService;
        this.auditLogger = auditLogger;
        this.agentTemplateService = agentTemplateService;
        this.contextTemplateService = contextTemplateService;
        this.requesterAuthority = requesterAuthority;
        this.configBundleService = configBundleService;
    }

    /** Decision #33: agent-config (instructions / workersDir) is not readable by non-admins. */
    private static final Set<String> ADMIN_ONLY_READ_DOMAINS = Set.of("agent-config");

    /** One detail string for both MCP write faces: they share an atom, so they must read alike. */
    private static final String MCP_WRITE_FORBIDDEN_DETAIL =
            "Workspace MCP configuration is not writable by this member";
    private static final String STDIO_ENV_UNSUPPORTED_DETAIL =
            "stdio MCP env is not supported; XH does not inject process environment for stdio servers";

    /**
     * PLAN-0651 M3 T3.6 (A1): the instance-layer read surface is the N2 atom,
     * {@code READ_INSTANCE_CONTENT}, evaluated at instance scope.
     */
    private boolean canReadInstanceContent() {
        return holdsInstanceAtom(ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT);
    }

    /**
     * PLAN-0651 M3 T3.6 (A1): unmasked secret values are the N4 atom,
     * {@code VIEW_SECRET_CONTENT}, evaluated at instance scope. Not holding it masks (never rejects),
     * so the 200-with-mask shape of decision #33 is preserved.
     */
    private boolean canViewSecretContent() {
        return holdsInstanceAtom(ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT);
    }

    private boolean holdsInstanceAtom(String actionClass) {
        UUID subject = currentUserId();
        return subject != null && requesterAuthority.holdsActionAtom(subject, actionClass, null);
    }

    /**
     * PLAN-0773 / task-229: does the caller hold {@code actionClass} <b>for this workspace</b>?
     *
     * <p>Callers must run {@code workspaceService.requireAccessibleWorkspace(wsId, userId)} FIRST:
     * a non-member has to keep the 404 that hides whether the workspace exists, so a 403 here may
     * only be reached by a member whose role lacks the atom (WS_VIEWER). Reversing the two would
     * turn "not found" into "not allowed" and leak existence — the one ordering rule of this gate.
     */
    /**
     * task-309: the enumerated value domain of {@code config_audit.atom_source}. Each id names an
     * atom-gated door that reaches {@code ConfigService#createAudit}; the DB CHECK mirrors this set, so
     * a new door must land here and in V158's CHECK in the same change.
     */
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
        // task-248: rejection side is WARN/JSONL only — never durable audit (spec/security/audit.md:22).
        // The canonical deny line carries the atom but no door name, and H2/H3 share the same atom
        // (MANAGE_WORKSPACE_MCP), so the door is prepended on its own line: otherwise "which door was
        // refused" is unanswerable from the logs. Signature change is local to this private helper;
        // the durable/allow side is untouched (its write amplification is a pending ruling).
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
        // PLAN-0559: an explicit workspace id may only name the effective
        // request workspace; it must not override the tenant context.
        String explicit = headerWorkspaceId != null && !headerWorkspaceId.isBlank()
                ? headerWorkspaceId
                : queryWorkspaceId;
        TenantContext.requireWorkspaceMatches(explicit);
        String normalized = TenantContext.normalizeWorkspaceId(explicit);
        return normalized != null ? normalized : TenantContext.getWorkspaceId();
    }

    /**
     * task-1863: the workspace-scoped config routes take their workspace from the path. The
     * request header is not consulted, so a stale tab context cannot redirect the write.
     */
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

    /** Returns a problem response when this member may not write this workspace's config. */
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

    // ------------------------------------------------------------------
    // Read (UI)
    // ------------------------------------------------------------------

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

    /**
     * task-1863: workspace-scoped config read. The path workspace is authoritative; the request
     * header is deliberately not consulted here. {@code layer=workspace} reads this workspace's
     * own row set, while an omitted layer (or {@code layer=merged}) reads the merged effective view
     * for that workspace.
     */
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

    /**
     * task-1863: metadata for one workspace-scoped domain. It keeps the existing per-key
     * provenance shape and reads the same workspace row set as the domain GET above.
     */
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
        // task-1411 批 B：agent-templates 并进 agent-config 后，这个域不再是 explicit-only，
        // layer-less 的合并读必须放行（agent-runtime 本来就是合并读域）。
        if ("context-templates".equals(domain) && layer == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Context templates require an explicit config layer");
        }
        if (!canReadInstanceContent()) {
            // task-1411 批 B：`model-config` 是普通域，但模板三键原本靠 explicit-only 允许
            // 非管理员读实例层（发布模板要能被普通用户看到）。这里按 key 投影放行：
            // 只回 TEMPLATE_KEYS，profile/modelParams 等实例层配置仍对非管理员不可读。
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
        if ("agent-config".equals(domain) && "instance".equals(layer) && !canReadInstanceContent()) {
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
        if (!canReadInstanceContent()) {
            raw = filterNonAdminEntries(domain, raw);
            if (ConfigService.MODEL_CONFIG_DOMAIN.equals(domain)) {
                raw = new LinkedHashMap<>(raw);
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
            // PLAN-0307 T2.14 (#22): expose env-locked keys + their env-effective
            // values so the UI can lock/disable the fields (T2.17) instead of
            // silently showing a value the env layer overrides. T2.17 widened this
            // to layer views too: the env layer is global, so every layer tab must
            // be able to render the lock state.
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

    // ------------------------------------------------------------------
    // Write (UI)
    // ------------------------------------------------------------------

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

    /**
     * D-928 / PLAN-0766 M2: writes to the shared workspace-default layer carry the
     * {@code MANAGE_WORKSPACE_DEFAULT_CONFIG} action atom (task-158 contract, D-931) —
     * never a role-name check. Non-writable domains fail closed with 400
     * {@code DOMAIN_NOT_WORKSPACE_WRITABLE} from the service layer.
     */
    @PreAuthorize("@requesterAuthority.holdsActionAtom('MANAGE_WORKSPACE_DEFAULT_CONFIG')")
    @PutMapping("/api/v1/config/workspace-default/{domain}")
    public ResponseEntity<Map<String, Object>> putWorkspaceDefaultConfig(
            @PathVariable String domain,
            @RequestBody Map<String, String> body) {
        return writeLayer("workspace-default", domain, body, "admin", null, null, DOOR_W1);
    }

    /**
     * task-344 / D-1213: the clear receipt returned by both config DELETE doors. {@code entries}
     * is the number of top-level entries the removed row held — for {@code providerModelBindings}
     * that is the number of connection bindings on THIS layer (a whole-key clear wipes every
     * connection's binding, not just one), for {@code connectionDefaultTemplates} the number of
     * per-connection defaults. It is additive to the documented {@code 200 Cleared}, and it exists
     * so a caller can state "this removes N" instead of quoting prose nobody sees.
     */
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
        // task-309: H1 is the only config_audit-backed door; H2/H3 write MCP rows elsewhere.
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

    /**
     * task-207 / D-1587: the 200 body of a layer write. {@code status} and {@code keys} are unchanged;
     * for the {@code agent-config} domain it also carries the whole-list removal receipt
     * ({@code removedCount} + {@code removedIds}: ids only, never prompt text) that
     * {@code AgentTemplateService#putConfigLayerReport} computed from the pre-write layer. Nothing
     * here is a gate — the same write that answered 200 before still answers 200.
     */
    private Map<String, Object> written(AgentTemplateService.WriteReport report, int keys) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "ok");
        response.put("keys", keys);
        if (report != null) {
            response.put("removedCount", report.removedCount());
            response.put("removedIds", report.removedIds());
        }
        return response;
    }

    private ResponseEntity<Map<String, Object>> writeLayer(
            String layer, String domain, Map<String, String> body, String changedBy,
        UUID userId, UUID workspaceId, String atomSource) {
        try {
            // D-928 / PLAN-0766 (task-196): the layer-level domain guard must run BEFORE the
            // template-service dispatch. Otherwise a non-writable domain reaches the template
            // schema validator first and answers 400 INVALID_CONTEXT_TEMPLATE — same status, wrong
            // verdict — while DELETE (no template dispatch) already answers
            // DOMAIN_NOT_WORKSPACE_WRITABLE. One gate, one place: do not re-add this check inside
            // the template services (two copies would drift).
            // task-1411 批 B：模板三键随 `model-config` 并域后仍允许在 workspace 层写
            // （D-1140：workspace 自有连接的按模型绑定写在自己那一层）。判据是 **key** 级，
            // 不是把整个 model-config 放回 workspace 可写集（那会让 profile 回退 D-1122 T2.4）。
            boolean templateOnlyWrite = ConfigService.allowsTemplateOnlyWrite(layer, domain, body == null ? Map.of() : body);
            if (!ConfigService.isLayerWritable(layer, domain) && !templateOnlyWrite) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.BAD_REQUEST, "DOMAIN_NOT_WORKSPACE_WRITABLE",
                        "Domain is not writable at the " + layer + " layer: " + domain);
            }
            AgentTemplateService.WriteReport templateReport = null;
            if ("agent-config".equals(domain)) {
                // task-1411 批 B：`agent-config` 并掉了 `agent-runtime`，但只有模板键（presets/templates）
                // 归 AgentTemplateService；其余键（runMaxTurns/instructions/…）必须走通用配置面，
                // 否则会被模板 schema 拒成 400。
                Map<String, String> templatePart = new LinkedHashMap<>();
                for (Map.Entry<String, String> entry : body.entrySet()) {
                    if ("presets".equals(entry.getKey()) || "templates".equals(entry.getKey())) {
                        templatePart.put(entry.getKey(), entry.getValue());
                    }
                }
                if (!templatePart.isEmpty()) {
                    UUID actorId = currentUserId();
                    if (actorId == null) {
                        return ProblemDetailsHandler.missingPrincipal("User context is required");
                    }
                    templateReport = agentTemplateService.putConfigLayerReport(
                            actorId.toString(), layer, userId, workspaceId, templatePart);
                }
                Map<String, String> rest = new LinkedHashMap<>(body);
                rest.keySet().removeAll(templatePart.keySet());
                if (!rest.isEmpty()) {
                    configService.putLayer(layer, domain, rest, changedBy, userId, workspaceId, atomSource);
                }
            } else if ("context-templates".equals(domain)) {
                UUID actorId = currentUserId();
                if (actorId == null) {
                    return ProblemDetailsHandler.missingPrincipal("User context is required");
                }
                contextTemplateService.putLayer(layer, body, actorId.toString(), userId, workspaceId);
            } else {
                configService.putLayer(layer, domain, body, changedBy, userId, workspaceId, atomSource);
            }
            log.info("Config updated: layer={}, domain={}, keys={}", layer, domain, body.size());
            return ResponseEntity.ok(written(templateReport, body.size()));
        } catch (ConfigService.ConfigOwnershipException e) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN,
                    "CONFIG_OWNERSHIP_VIOLATION",
                    "Provider credentials belong to provider_connections");
        } catch (ConfigService.ConfigAccessException e) {
            // Round-4: keep the concrete reason visible on the wire (T3.2 explicit errors).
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

    // ------------------------------------------------------------------
    // Import / export (management plane, instance layer)
    // ------------------------------------------------------------------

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
            ConfigService.ImportReport report = agentTemplateService.importConfig(
                    actorId.toString(), jsoncContent);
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

    // PLAN-0651 M3 T3.6: the export face is a management-plane read that can include secrets
    // (READ_INSTANCE_CONTENT ∧ VIEW_SECRET_CONTENT); no single action atom expresses that
    // composite, so the capability gate is kept unchanged rather than widening secrets to N2.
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
        // PLAN-0307 T2.25: export is audited (actor/time/has-secrets); the body
        // is never logged and must not be cached by intermediaries.
        auditLogger.recordConfigExport(
            TenantContext.getUserId(), "instance", includeSecrets,
            configService.countProviderConnections());
        return ResponseEntity.ok()
            .header("Content-Type", "application/json")
            .header("Cache-Control", "no-store")
            .body(jsonc);
    }

    // ------------------------------------------------------------------
    // task-84 (DSD-1480): zip bundle transport. The two single-JSONC endpoints above are the
    // compatibility light path and are deliberately left untouched: this pair is additive.
    // ------------------------------------------------------------------

    /**
     * Exports the instance layer as a zip bundle: {@code manifest.json} (formatVersion, createdAt,
     * layer, per-file sha256/bytes) plus {@code config/instance.jsonc} carrying the bytes of
     * {@link ConfigService#exportJsonc} verbatim.
     */
    @PreAuthorize("hasAuthority('cap:instance:admin')")
    @GetMapping("/api/v1/config/bundle/export")
    public ResponseEntity<byte[]> exportConfigBundle(
            @RequestParam(value = "layer", defaultValue = "instance") String layer,
            @RequestParam(value = "includeSecrets", defaultValue = "true") boolean includeSecrets) {
        if (!"instance".equals(layer)) {
            // A streaming return type (ResponseEntity<byte[]>) cannot carry a problem body, so this
            // face fails the same way the service layer does: the handler renders the RFC 9457 body.
            throw new CpApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Only the instance layer can be exported");
        }
        byte[] bundle = configBundleService.exportBundle(includeSecrets);
        // Same audit face as the JSONC export (PLAN-0307 T2.25): actor/time/has-secrets, body never logged.
        auditLogger.recordConfigExport(
            TenantContext.getUserId(), "instance", includeSecrets,
            configService.countProviderConnections());
        return ResponseEntity.ok()
            .header("Content-Type", "application/zip")
            .header("Content-Disposition", "attachment; filename=\"xihe-config-bundle.zip\"")
            .header("Cache-Control", "no-store")
            .body(bundle);
    }

    /**
     * Imports a zip bundle. Verification is complete before the first write (see
     * {@link ConfigBundleService#importBundle}), so a rejected bundle changes nothing; the response
     * shape matches the single-JSONC import exactly ({@code status/imported/skipped/warnings}).
     */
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

    // ------------------------------------------------------------------
    // Effective endpoint (execution modules, decision #19)
    // ------------------------------------------------------------------

    @GetMapping("/internal/v1/config/effective/{domain}")
    public ResponseEntity<Map<String, Object>> getEffectiveConfig(
            @PathVariable String domain,
            @RequestParam(value = "userId", required = false) String queryUserId,
            @RequestParam(value = "workspaceId", required = false) String queryWorkspaceId) {
        if (!ConfigService.DOMAINS.contains(domain)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_DOMAIN", "Unknown config domain");
        }
        // PLAN-0581 D9 (contract §8): before merging the user layer, the pair
        // (userId, workspaceId) must actually be a membership. The endpoint is
        // internal-service authenticated, but that only proves "some service is
        // calling" — without this check an internal caller could read another
        // user's layer by pairing its id with any workspace ("ws + foreign userId →
        // 200" was reproduced in PLAN-0590).
        //
        // Placed after the domain validation on purpose: an invalid domain stays a
        // 400 without paying for a membership query, and the check only applies when
        // BOTH parameters are present (instance-layer reads have no notion of
        // membership; a missing workspaceId must not 403).
        if (queryUserId != null && !queryUserId.isBlank()
                && queryWorkspaceId != null && !queryWorkspaceId.isBlank()) {
            try {
                if (!workspaceService.isWorkspaceMember(queryWorkspaceId.trim(), queryUserId.trim())) {
                    // Same code as the tenant interceptor's cross-workspace denial: no
                    // new code, and it does not disclose whether the workspace or the
                    // user exists.
                    return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN,
                            "WORKSPACE_FORBIDDEN", "User is not a member of this workspace");
                }
            } catch (IllegalArgumentException e) {
                // Malformed UUID: defer to the existing config-context validation so
                // the response stays 400 INVALID_REQUEST instead of a 500.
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

    // ------------------------------------------------------------------
    // MCP stdio servers (decision #27)
    // ------------------------------------------------------------------

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/workspaces/{workspaceId}/stdio-servers")
    public ResponseEntity<Map<String, Object>> getStdioServers(
            @PathVariable("workspaceId") String wsId) {
        String userId = TenantContext.getUserId();
        if (userId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        workspaceService.requireAccessibleWorkspace(wsId, userId);
        try {
            StdioSnapshot snapshot = stdioSnapshot(wsId);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("generation", snapshot.generation());
            response.put("hash", snapshot.hash());
            response.put("servers", plainServers(snapshot.servers()));
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("Failed to read stdio servers for workspace {}", wsId, e);
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.INTERNAL_SERVER_ERROR, "INVALID_MCP_CONFIG", "Persisted MCP configuration is invalid");
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/v1/workspaces/{workspaceId}/stdio-servers")
    public ResponseEntity<Map<String, Object>> putStdioServers(
            @PathVariable("workspaceId") String wsId,
            @RequestBody Map<String, Object> body) {
        String userId = TenantContext.getUserId();
        if (userId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        workspaceService.requireAccessibleWorkspace(wsId, userId);

        // PLAN-0773 / task-229 (H3): stdio-servers writes are a member capability no more — the
        // atom is MANAGE_WORKSPACE_MCP, shared with the legacy mcp-config door below so the same
        // role cannot be allowed at one door and refused at the other.
        if (!holdsWorkspaceAtom("h3", ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP, wsId)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", MCP_WRITE_FORBIDDEN_DETAIL);
        }
        Object rawServers = body == null ? null : body.get("servers");
        if (!(rawServers instanceof Map<?, ?> servers)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "servers is required");
        }
        Object rawGeneration = body.get("generation");
        Long expectedGeneration = rawGeneration instanceof Number number
                ? number.longValue()
                : null;
        if (expectedGeneration == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "generation is required");
        }

        try {
            StdioSnapshot current = stdioSnapshot(wsId);
            if (current.generation() != expectedGeneration) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.CONFLICT, "GENERATION_CONFLICT", "MCP configuration was updated concurrently");
            }
            Map<String, JsonNode> next = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : servers.entrySet()) {
                if (!(entry.getKey() instanceof String name) || entry.getValue() == null) {
                    return ProblemDetailsHandler.problemResponse(
                            HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Invalid stdio server entry");
                }
                JsonNode node = objectMapper.valueToTree(entry.getValue());
                if (!node.isObject()) {
                    return ProblemDetailsHandler.problemResponse(
                            HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Stdio server config must be an object");
                }
                if (node.has("env")) {
                    return ProblemDetailsHandler.problemResponse(
                            HttpStatus.BAD_REQUEST, "STDIO_ENV_UNSUPPORTED", STDIO_ENV_UNSUPPORTED_DETAIL);
                }
                next.put(name, node);
            }
            mcpProxyCatalogService.replaceStdioConfigs(wsId, next);
            StdioSnapshot updated = stdioSnapshot(wsId);
            return ResponseEntity.ok(Map.of(
                    "status", "ok",
                    "generation", updated.generation(),
                    "hash", updated.hash()));
        } catch (Exception e) {
            log.error("Failed to persist stdio servers for workspace {}", wsId, e);
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "MCP configuration is invalid");
        }
    }

    @GetMapping("/internal/v1/workspaces/{workspaceId}/stdio-servers")
    public ResponseEntity<Map<String, Object>> getInternalStdioServers(
            @PathVariable("workspaceId") String wsId) {
        workspaceService.requireActiveWorkspace(wsId);
        try {
            StdioSnapshot snapshot = stdioSnapshot(wsId, true);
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
        return stdioSnapshot(wsId, false);
    }

    private StdioSnapshot stdioSnapshot(String wsId, boolean enabledOnly) throws Exception {
        Map<String, JsonNode> servers = new LinkedHashMap<>();
        long generation = 0L;
        List<McpProxyCatalogService.StdioConfigView> rows = enabledOnly
                ? mcpProxyCatalogService.listEnabledStdioConfigs(wsId)
                : mcpProxyCatalogService.listStdioConfigs(wsId);
        for (McpProxyCatalogService.StdioConfigView row : rows) {
            servers.put(row.name(), row.config());
            if (row.updatedAt() != null) {
                generation = Math.max(generation, row.updatedAt().toEpochMilli());
            }
        }
        String hash = "sha256:" + sha256(objectMapper.writeValueAsString(servers));
        return new StdioSnapshot(generation, hash, servers);
    }

    private Map<String, Object> plainServers(Map<String, JsonNode> servers) {
        Map<String, Object> plain = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : servers.entrySet()) {
            plain.put(entry.getKey(), objectMapper.convertValue(entry.getValue(), Object.class));
        }
        return plain;
    }

    private static String sha256(String value) throws NoSuchAlgorithmException {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }

    // ------------------------------------------------------------------
    // Legacy mixed mcp-config endpoint (Claude Desktop paste experience)
    // ------------------------------------------------------------------

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/workspaces/{workspaceId}/mcp-config")
    public ResponseEntity<Map<String, Object>> getMcpConfig(@PathVariable("workspaceId") String wsId) {
        String userId = TenantContext.getUserId();
        if (userId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        workspaceService.requireAccessibleWorkspace(wsId, userId);
        return getMixedMcpConfig(wsId);
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/v1/workspaces/{workspaceId}/mcp-config")
    public ResponseEntity<Map<String, Object>> putMcpConfig(
            @PathVariable("workspaceId") String wsId,
            @RequestBody Map<String, Object> body) {
        String userId = TenantContext.getUserId();
        if (userId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        workspaceService.requireAccessibleWorkspace(wsId, userId);
        // PLAN-0773 / task-229 (H2): the legacy mixed door writes the same catalog rows as the
        // stdio-servers door, so it answers to the same atom and the same detail string.
        if (!holdsWorkspaceAtom("h2", ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP, wsId)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", MCP_WRITE_FORBIDDEN_DETAIL);
        }
        Object raw = body == null ? null : body.get("mcpServers");
        if (!(raw instanceof Map<?, ?> servers)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "mcpServers is required");
        }
        Map<String, JsonNode> stdio = new LinkedHashMap<>();
        Map<String, McpProxyCatalogService.RemoteEndpointInput> remoteEndpoints = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : servers.entrySet()) {
            if (!(entry.getKey() instanceof String name) || !(entry.getValue() instanceof Map<?, ?> value)) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Invalid mcpServers entry");
            }
            boolean hasCommand = value.containsKey("command") || value.containsKey("args");
            boolean hasRemote = value.containsKey("url") || value.containsKey("endpoint")
                    || "http".equals(value.get("type"));
            if (hasCommand && hasRemote) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "MCP server entry mixes stdio and remote fields: " + name);
            }
            if (hasCommand) {
                JsonNode node = objectMapper.valueToTree(value);
                if (node.has("env")) {
                    return ProblemDetailsHandler.problemResponse(
                            HttpStatus.BAD_REQUEST, "STDIO_ENV_UNSUPPORTED", STDIO_ENV_UNSUPPORTED_DETAIL);
                }
                stdio.put(name, node);
            } else if (hasRemote) {
                Object endpoint = value.containsKey("url") ? value.get("url") : value.get("endpoint");
                if (!(endpoint instanceof String url) || url.isBlank()) {
                    return ProblemDetailsHandler.problemResponse(
                            HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Remote MCP server requires a url");
                }
                // PLAN-0759 / BL-548: the OAuth client block is server-level config, not
                // per-user state, so it lives on the remote row alongside the endpoint.
                remoteEndpoints.put(name, toRemoteEndpointInput(url, value.get("oauth")));
            } else {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "MCP server entry has neither stdio nor remote fields: " + name);
            }
        }
            mcpProxyCatalogService.replaceStdioConfigs(wsId, stdio);
            mcpProxyCatalogService.saveRemoteEndpoints(wsId, remoteEndpoints);
        log.info("MCP config saved for workspace {}: stdio={}, remote={}",
                wsId, stdio.size(), remoteEndpoints.size());
        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    /**
     * PLAN-0759 / BL-548: read the optional {@code oauth} object from a remote entry.
     * Accepted shape is the nested object the UI sends; every field is optional so a
     * bare {@code {url}} entry keeps working. Values that are not strings are ignored
     * rather than failing the whole save (the endpoint itself is already validated).
     */
    private static McpProxyCatalogService.RemoteEndpointInput toRemoteEndpointInput(String url, Object oauth) {
        if (!(oauth instanceof Map<?, ?> map)) {
            return new McpProxyCatalogService.RemoteEndpointInput(url, null, null, null, null, null);
        }
        return new McpProxyCatalogService.RemoteEndpointInput(
                url,
                textOrNull(map.get("clientId")),
                textOrNull(map.get("authorizationEndpoint")),
                textOrNull(map.get("tokenEndpoint")),
                textOrNull(map.get("redirectUri")),
                textOrNull(map.get("scope")));
    }

    private static String textOrNull(Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    private static void putIfNotBlank(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    private ResponseEntity<Map<String, Object>> getMixedMcpConfig(String wsId) {
        try {
            Map<String, Object> servers = new LinkedHashMap<>();
            // task-984: the canonical grant-resource id per raw server name. Clients must not
            // rebuild `mcp:<rawName>` themselves — GrantResourcePattern only accepts the
            // canonical shape, so a raw key with capitals/spaces would be refused on write.
            Map<String, Object> canonicalIds = new LinkedHashMap<>();
            for (McpProxyCatalogService.StdioConfigView row :
                    mcpProxyCatalogService.listStdioConfigs(wsId)) {
                servers.put(row.name(), objectMapper.convertValue(row.config(), Object.class));
                if (row.canonicalId() != null) {
                    canonicalIds.put(row.name(), row.canonicalId());
                }
            }
            for (McpProxyCatalogService.RemoteServerConfigView row :
                    mcpProxyCatalogService.listEnabledRemoteConfigs(wsId)) {
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("url", row.endpoint());
                value.put("type", "http");
                // PLAN-0759 / BL-548: round-trip the OAuth client block so the UI can
                // render the authorize entry (previously dropped on PUT, so the UI list
                // was always empty and the entry unreachable since 2026-09-11).
                Map<String, Object> oauth = new LinkedHashMap<>();
                putIfNotBlank(oauth, "clientId", row.oauthClientId());
                putIfNotBlank(oauth, "authorizationEndpoint", row.oauthAuthorizationEndpoint());
                putIfNotBlank(oauth, "tokenEndpoint", row.oauthTokenEndpoint());
                putIfNotBlank(oauth, "redirectUri", row.oauthRedirectUri());
                putIfNotBlank(oauth, "scope", row.oauthScope());
                if (!oauth.isEmpty()) {
                    value.put("oauth", oauth);
                }
                servers.putIfAbsent(row.name(), value);
                if (row.canonicalId() != null) {
                    canonicalIds.putIfAbsent(row.name(), row.canonicalId());
                }
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("mcpServers", servers);
            response.put("canonicalIds", canonicalIds);
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("Failed to read MCP config for workspace {}", wsId, e);
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.INTERNAL_SERVER_ERROR, "INVALID_MCP_CONFIG", "Persisted MCP configuration is invalid");
        }
    }
}



