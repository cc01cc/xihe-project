package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import jakarta.annotation.PostConstruct;

/**
 * task-1857: materializes real tool descriptors, resolves the three configuration layers and
 * enforces the direction rule (workspace may only narrow, session may only set a concrete value).
 */
@Service
public class ToolDescriptorService {

    public static final String LAYER_INSTANCE = ToolDescriptorModel.LAYER_INSTANCE;
    public static final String LAYER_WORKSPACE = ToolDescriptorModel.LAYER_WORKSPACE;
    public static final String LAYER_SESSION = ToolDescriptorModel.LAYER_SESSION;

    private final ToolDescriptorRepository descriptors;
    private final ToolSettingRepository settings;
    private final ObjectMapper json;
    private final AuditLogger audit;
    private final SessionService sessions;

    public ToolDescriptorService(ToolDescriptorRepository descriptors, ToolSettingRepository settings,
                                 ObjectMapper json, AuditLogger audit, SessionService sessions) {
        this.descriptors = descriptors;
        this.settings = settings;
        this.json = json;
        this.audit = audit;
        this.sessions = sessions;
    }

    @PostConstruct
    @Transactional
    void materializeBuiltins() {
        for (ToolDescriptorRegistry.Descriptor descriptor : ToolDescriptorRegistry.builtins(json)) {
            upsertDescriptor(descriptor);
        }
    }

    /** Materializes the static Runtime tool census plus any live MCP aliases. Idempotent. */
    @Transactional
    public void materialize() {
        materializeBuiltins();
    }

    /** Materialize one MCP alias already discovered by the proxy catalog. */
    @Transactional
    public void materializeMcp(String issuedName) {
        if (issuedName == null || issuedName.isBlank()) {
            return;
        }
        upsertDescriptor(ToolDescriptorRegistry.mcp(json, issuedName));
    }

    @Transactional(readOnly = true)
    public List<ToolDescriptorModel.ResolvedTool> list(String userId, String workspaceId, String sessionId) {
        UUID user = uuid(userId, "user");
        UUID workspace = workspaceId == null || workspaceId.isBlank() ? null
                : uuid(workspaceId, "workspace");
        if (sessionId != null && !sessionId.isBlank()) {
            Session session = sessions.requireWorkspaceContext(sessionId, workspaceId);
            sessions.requireReadable(sessionId, userId, session.getWorkspaceId());
        }
        ToolDescriptorModel.LayerState sessionLayer = sessionId == null || sessionId.isBlank() ? null
                : setting(LAYER_SESSION, sessionId)
                .map(entity -> ToolDescriptorModel.layer(LAYER_SESSION,
                        entity.getValuesJson(), "{}", entity.getRevision(), json))
                .orElse(null);
        String workspaceScope = workspace == null ? "-" : workspace.toString();
        ToolDescriptorModel.LayerState workspaceLayer = workspace == null ? null
                : setting(LAYER_WORKSPACE, workspaceScope)
                .map(entity -> ToolDescriptorModel.layer(LAYER_WORKSPACE,
                        entity.getValuesJson(), entity.getBoundsJson(), entity.getRevision(), json))
                .orElse(null);
        ToolDescriptorModel.LayerState instanceLayer = setting(LAYER_INSTANCE, "-")
                .map(entity -> ToolDescriptorModel.layer(LAYER_INSTANCE,
                        entity.getValuesJson(), entity.getBoundsJson(), entity.getRevision(), json))
                .orElseGet(() -> ToolDescriptorModel.layer(LAYER_INSTANCE, "{}", "{}", 0, json));
        List<ToolDescriptorEntity> rows = descriptors.findAll().stream()
                .sorted(Comparator.comparing(ToolDescriptorEntity::getId))
                .toList();
        List<ToolDescriptorModel.ResolvedTool> result = new ArrayList<>();
        for (ToolDescriptorEntity row : rows) {
            result.add(ToolDescriptorModel.resolve(
                    ToolDescriptorModel.descriptor(row, json), instanceLayer, workspaceLayer,
                    sessionLayer, json));
        }
        return result;
    }

    @Transactional(readOnly = true)
    public ToolDescriptorModel.ResolvedTool detail(String toolId, String workspaceId, String sessionId) {
        ToolDescriptorEntity descriptor = descriptors.findById(toolId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "TOOL_DESCRIPTOR_NOT_FOUND", "Unknown tool descriptor: " + toolId));
        ToolDescriptorModel.LayerState instanceLayer = setting(LAYER_INSTANCE, "-")
                .map(entity -> ToolDescriptorModel.layer(LAYER_INSTANCE,
                        entity.getValuesJson(), entity.getBoundsJson(), entity.getRevision(), json))
                .orElseGet(() -> ToolDescriptorModel.layer(LAYER_INSTANCE, "{}", "{}", 0, json));
        ToolDescriptorModel.LayerState workspaceLayer = workspaceId == null ? null
                : setting(LAYER_WORKSPACE, workspaceId)
                .map(entity -> ToolDescriptorModel.layer(LAYER_WORKSPACE,
                        entity.getValuesJson(), entity.getBoundsJson(), entity.getRevision(), json))
                .orElse(null);
        ToolDescriptorModel.LayerState sessionLayer = sessionId == null ? null
                : setting(LAYER_SESSION, sessionId)
                .map(entity -> ToolDescriptorModel.layer(LAYER_SESSION,
                        entity.getValuesJson(), "{}", entity.getRevision(), json))
                .orElse(null);
        return ToolDescriptorModel.resolve(ToolDescriptorModel.descriptor(descriptor, json),
                instanceLayer, workspaceLayer, sessionLayer, json);
    }

    /**
     * Write one layer. Instance accepts values + hard bounds; workspace accepts values + tighter
     * bounds; session accepts values only. Rejecting widening/no-op is a 4xx, never truncation.
     */
    @Transactional
    public ToolDescriptorModel.ResolvedTool write(String layer, String toolId, String workspaceId,
                                                  String sessionId, JsonNode values,
                                                  JsonNode bounds) {
        requireLayerAccess(layer, workspaceId, sessionId);
        ToolDescriptorEntity descriptor = descriptors.findById(toolId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "TOOL_DESCRIPTOR_NOT_FOUND", "Unknown tool descriptor: " + toolId));
        if (!descriptor.isEnabled()) {
            throw new CpApiException(HttpStatus.CONFLICT, "TOOL_DISABLED", "Tool is disabled: " + toolId);
        }
        if (!descriptorLevels(descriptor).contains(layer)) {
            throw new CpApiException(HttpStatus.CONFLICT, "TOOL_LEVEL_NOT_CONFIGURABLE",
                    "Tool " + toolId + " does not allow the " + layer + " layer");
        }
        String scope = scopeFor(layer, workspaceId, sessionId);
        Map<String, Object> valueMap = ToolDescriptorModel.values(values);
        Map<String, ToolDescriptorModel.Bound> boundMap = layer.equals(LAYER_SESSION)
                ? Map.of() : ToolDescriptorModel.bounds(bounds);
        ToolDescriptorModel.DescriptorView view = ToolDescriptorModel.descriptor(descriptor, json);
        ToolDescriptorModel.LayerState current = setting(layer, scope)
                .map(entity -> ToolDescriptorModel.layer(layer, entity.getValuesJson(),
                        entity.getBoundsJson(), entity.getRevision(), json))
                .orElse(new ToolDescriptorModel.LayerState(layer, Map.of(), Map.of(), 0));
        ToolDescriptorModel.LayerState next = new ToolDescriptorModel.LayerState(
                layer, valueMap, boundMap, current.revision() + 1);

        ToolDescriptorModel.LayerState instanceLayer = layer.equals(LAYER_INSTANCE) ? next
                : setting(LAYER_INSTANCE, "-")
                .map(entity -> ToolDescriptorModel.layer(LAYER_INSTANCE,
                        entity.getValuesJson(), entity.getBoundsJson(), entity.getRevision(), json))
                .orElseGet(() -> ToolDescriptorModel.layer(LAYER_INSTANCE, "{}", "{}", 0, json));
        ToolDescriptorModel.LayerState workspaceLayer = layer.equals(LAYER_WORKSPACE) ? next
                : workspaceId == null ? null
                : setting(LAYER_WORKSPACE, workspaceId)
                .map(entity -> ToolDescriptorModel.layer(LAYER_WORKSPACE,
                        entity.getValuesJson(), entity.getBoundsJson(), entity.getRevision(), json))
                .orElse(null);
        ToolDescriptorModel.LayerState sessionLayer = layer.equals(LAYER_SESSION) ? next
                : sessionId == null ? null
                : setting(LAYER_SESSION, sessionId)
                .map(entity -> ToolDescriptorModel.layer(LAYER_SESSION,
                        entity.getValuesJson(), "{}", entity.getRevision(), json))
                .orElse(null);
        ToolDescriptorModel.ResolvedTool resolved = ToolDescriptorModel.resolve(view,
                instanceLayer, workspaceLayer, sessionLayer, json);

        ToolSettingEntity entity = setting(layer, scope).orElseGet(ToolSettingEntity::new);
        if (entity.getId() == null) {
            entity.setId(new ToolSettingEntity.Key(toolId, layer, scope));
        }
        entity.setValuesJson(ToolDescriptorModel.encodeValues(valueMap, json));
        entity.setBoundsJson(layer.equals(LAYER_SESSION)
                ? "{}" : ToolDescriptorModel.encodeBounds(boundMap, json));
        entity.setRevision(current.revision() + 1);
        entity.setUpdatedBy(TenantContext.getUserId() == null
                ? "system" : TenantContext.getUserId());
        settings.save(entity);
        audit.record(null, toolId, "tool_setting_updated",
                "layer=" + layer + " scope=" + scope + " revision=" + entity.getRevision()
                        + " parameters=" + valueMap.keySet());
        return resolved;
    }

    private void requireLayerAccess(String layer, String workspaceId, String sessionId) {
        switch (layer) {
            case LAYER_INSTANCE -> {
                if (TenantContext.getUserId() == null) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Authentication required");
                }
                if (!instanceAdmin()) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "instance tool settings require instance administrator");
                }
            }
            case LAYER_WORKSPACE -> {
                if (workspaceId == null || workspaceId.isBlank()) {
                    throw CpApiException.workspaceContextRequired();
                }
                String role = TenantContext.getWorkspaceRole();
                if (!WorkspaceRole.canManage(role) && !instanceAdmin()) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "workspace tool settings require workspace owner or administrator");
                }
            }
            case LAYER_SESSION -> {
                if (sessionId == null || sessionId.isBlank()) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                            "sessionId is required for the session layer");
                }
                if (workspaceId == null || workspaceId.isBlank()) {
                    throw CpApiException.workspaceContextRequired();
                }
                String userId = TenantContext.getUserId();
                if (userId == null) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Authentication required");
                }
                sessions.requireCurrent(sessionId, userId, workspaceId);
            }
            default -> throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "layer must be instance/workspace/session");
        }
    }

    private boolean instanceAdmin() {
        // The existing policy vocabulary owns instance administration. Reusing it avoids adding
        // a catalog atom in this task (PermissionCatalogData is owned by another lane).
        return CapabilityAuthorities.hasCapability(PermissionAtomCatalog.CAP_INSTANCE_ADMIN);
    }

    private static String scopeFor(String layer, String workspaceId, String sessionId) {
        return switch (layer) {
            case LAYER_INSTANCE -> "-";
            case LAYER_WORKSPACE -> requireText(workspaceId, "workspaceId");
            case LAYER_SESSION -> requireText(sessionId, "sessionId");
            default -> throw new IllegalStateException("unknown layer " + layer);
        };
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " is required");
        }
        return value;
    }

    private java.util.Optional<ToolSettingEntity> setting(String layer, String scope) {
        return settings.findAll().stream()
                .filter(row -> row.getId() != null
                        && layer.equals(row.getId().getLayer())
                        && scope.equals(row.getId().getScopeId()))
                .findFirst();
    }

    private void upsertDescriptor(ToolDescriptorRegistry.Descriptor descriptor) {
        ToolDescriptorEntity entity = descriptors.findById(descriptor.id())
                .orElseGet(ToolDescriptorEntity::new);
        if (entity.getId() == null) {
            entity.setId(descriptor.id());
        }
        entity.setDisplayName(descriptor.displayName());
        entity.setDescription(descriptor.description());
        entity.setSource(descriptor.source());
        entity.setParameterSchema(descriptor.parameterSchema());
        entity.setInstanceDefaults(descriptor.instanceDefaults());
        entity.setHardBounds(descriptor.hardBounds());
        entity.setConfigurableLevels(String.join(",", descriptor.configurableLevels()));
        entity.setCapabilityAtom(descriptor.capabilityAtom());
        entity.setEnabled(descriptor.enabled());
        entity.setRevision(entity.getRevision() + 1);
        descriptors.save(entity);
    }

    private static List<String> descriptorLevels(ToolDescriptorEntity descriptor) {
        String raw = descriptor.getConfigurableLevels();
        return raw == null || raw.isBlank() ? List.of()
                : java.util.Arrays.stream(raw.split(",")).map(String::trim).toList();
    }

    private static UUID uuid(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " is required");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " must be a uuid");
        }
    }

    /** Stable content hash for an effective value, useful to clients and tests without raw bytes. */
    public static String valueHash(Object value) {
        try {
            return java.util.HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(String.valueOf(value).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }
}
