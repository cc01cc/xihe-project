package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.policy.entity.ToolFaceEntity;
import com.cc01cc.p.xihe.cp.policy.repository.ToolFaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
@Primary
public class DbPolicyContextProvider implements PolicyContextProvider {
    private static final Logger log = LoggerFactory.getLogger(DbPolicyContextProvider.class);
    private static final String SCOPE_INSTANCE = "instance";
    private static final String SCOPE_WORKSPACE = "workspace";
    static final String APPROVAL_POLICY_DOMAIN = "approval-policy";
    static final String APPROVAL_MODE_KEY = "mode";
    static final String APPROVAL_ASK_KEY = "askActionClasses";
    private static final tools.jackson.databind.ObjectMapper ASK_MAPPER =
            new tools.jackson.databind.ObjectMapper();
    private final ToolFaceRepository faceRepository;
    private final SessionApprovalMode sessionApprovalMode;
    private final PolicyVersion policyVersion;
    private final ConfigService configService;
    private final Map<String, CachedContext> cache = new ConcurrentHashMap<>();
    public DbPolicyContextProvider(ToolFaceRepository faceRepository,
                                   SessionApprovalMode sessionApprovalMode,
                                   PolicyVersion policyVersion, ConfigService configService) {
        this.faceRepository = faceRepository;
        this.sessionApprovalMode = sessionApprovalMode;
        this.policyVersion = policyVersion;
        this.configService = configService;
    }
    private record CachedContext(long version,
                                 Map<String, ToolFaceRegistry.Face> faces) {
        CachedContext {
            faces = Map.copyOf(faces);
        }
    }
    @Override
    @Transactional(readOnly = true)
    public PolicyContext load(String userId, String workspaceId, String sessionId) {
        try {
            long version = policyVersion.current();
            String cacheKey = cacheKey(userId, workspaceId);
            CachedContext cached = cache.get(cacheKey);
            if (cached == null || cached.version() != version) {
                cached = loadDbContext(workspaceId, version);
                cache.put(cacheKey, cached);
            }
            String sessionMode = sessionApprovalMode.modeOf(sessionId).orElse(null);
            ApprovalConfig config = approvalConfig(userId, workspaceId);
            String inheritedMode = config == null ? null : config.mode();
            String mode;
            PolicyLayer modeLayer;
            if (sessionMode != null
                    && strictestMode(sessionMode, inheritedMode).equals(sessionMode)) {
                mode = sessionMode;
                modeLayer = PolicyLayer.SESSION;
            } else if (inheritedMode != null) {
                mode = inheritedMode;
                modeLayer = config.layer();
            } else {
                mode = null;
                modeLayer = null;
            }
            List<String> ask = config == null ? null : config.askActionClasses();
            PolicyLayer askLayer = config == null || config.askActionClasses() == null
                    ? PolicyLayer.BUILTIN : config.layer();
            return new PolicyContext(cached.faces(), mode, modeLayer, sessionMode, ask, askLayer);
        } catch (RuntimeException e) {
            log.error("[POLICY] failed to load policy context, failing closed userId={} workspaceId={} sessionId={}",
                    userId, workspaceId, sessionId, e);
            String sessionMode = sessionApprovalMode.modeOf(sessionId).orElse(null);
            return PolicyContext.failedClosed(sessionMode);
        }
    }
    @Override
    @Transactional(readOnly = true)
    public PolicyContext load(String userId, String workspaceId, String sessionId, String principalId) {
        return load(userId, workspaceId, sessionId);
    }
    private static String strictestMode(String a, String b) {
        return modeRank(a) >= modeRank(b) ? a : b;
    }
    private static int modeRank(String mode) {
        if (LayeredPolicyResolver.MODE_MANUAL.equalsIgnoreCase(mode)) {
            return 1;
        }
        if (LayeredPolicyResolver.MODE_AUTO.equalsIgnoreCase(mode)) {
            return 0;
        }
        return -1;
    }
    private ApprovalConfig approvalConfig(String userId, String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return null;
        }
        try {
            ConfigService.EffectiveConfig effective = configService.effective(
                    APPROVAL_POLICY_DOMAIN, parseUuid(userId), parseUuid(workspaceId));
            String mode = null;
            String raw = effective.entries().get(APPROVAL_MODE_KEY);
            if (raw != null && !raw.isBlank()) {
                String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
                if (SessionPolicyState.MODES.contains(normalized)) {
                    mode = normalized;
                } else {
                    log.warn("[POLICY] ignoring unsupported {}.{} (fail-closed to manual)",
                            APPROVAL_POLICY_DOMAIN, APPROVAL_MODE_KEY);
                }
            }
            List<String> ask = null;
            String rawAsk = effective.entries().get(APPROVAL_ASK_KEY);
            if (rawAsk != null && !rawAsk.isBlank()) {
                ask = parseAskClasses(rawAsk);
            }
            if (mode == null && ask == null) {
                return null;
            }
            return new ApprovalConfig(mode, ask, layerOfSource(effective.source()));
        } catch (RuntimeException e) {
            log.error("[POLICY] approval-policy lookup failed, falling back to manual/default ask list "
                    + "userId={} workspaceId={}", userId, workspaceId, e);
            return null;
        }
    }
    private List<String> parseAskClasses(String raw) {
        try {
            tools.jackson.databind.JsonNode node =
                    ASK_MAPPER.readTree(raw.trim());
            if (!node.isArray()) {
                throw new IllegalArgumentException("askActionClasses must be an array");
            }
            List<String> values = new ArrayList<>();
            for (tools.jackson.databind.JsonNode item : node) {
                if (!item.isTextual()) {
                    throw new IllegalArgumentException("askActionClasses entries must be strings");
                }
                String value = item.asText().trim();
                if (value.isEmpty() || value.length() > 64) {
                    throw new IllegalArgumentException("askActionClasses entries must be 1-64 chars");
                }
                if (!values.contains(value)) {
                    values.add(value);
                }
            }
            return List.copyOf(values);
        } catch (Exception e) {
            log.warn("[POLICY] ignoring malformed {}.{} failureType={} (fail-closed to default ask list)",
                    APPROVAL_POLICY_DOMAIN, APPROVAL_ASK_KEY, e.getClass().getSimpleName());
            return null;
        }
    }
    private static PolicyLayer layerOfSource(String source) {
        if (source == null) {
            return null;
        }
        return switch (source) {
            case "workspace" -> PolicyLayer.WORKSPACE;
            case "workspace-default" -> PolicyLayer.WORKSPACE_DEFAULT;
            case "user" -> PolicyLayer.USER;
            case "instance", "env" -> PolicyLayer.INSTANCE;
            default -> null;
        };
    }
    private record ApprovalConfig(String mode, List<String> askActionClasses, PolicyLayer layer) {}
    private static java.util.UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return java.util.UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    private CachedContext loadDbContext(String workspaceId, long version) {
        return new CachedContext(version, loadFaces(workspaceId));
    }
    private static String cacheKey(String userId, String workspaceId) {
        return (userId == null ? "" : userId) + "|" + (workspaceId == null ? "" : workspaceId);
    }
    private Map<String, ToolFaceRegistry.Face> loadFaces(String workspaceId) {
        Map<String, ToolFaceRegistry.Face> faces = new HashMap<>();
        faceRepository.findByScopeAndOwnerIdIsNullOrderByCreatedAtAscIdAsc(SCOPE_INSTANCE)
                .forEach(face -> faces.put(face.getTool(), toFace(face)));
        if (workspaceId != null) {
            faceRepository.findByScopeAndOwnerIdOrderByCreatedAtAscIdAsc(SCOPE_WORKSPACE, workspaceId)
                    .forEach(face -> faces.put(face.getTool(), toFace(face)));
        }
        return faces;
    }
    private static ToolFaceRegistry.Face toFace(ToolFaceEntity entity) {
        return new ToolFaceRegistry.Face(entity.getActionClass(), toShape(entity.getShape()));
    }
    private static ToolShape toShape(String value) {
        return ToolShape.valueOf(value.toUpperCase());
    }
}
