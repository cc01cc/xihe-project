package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.policy.SessionConfigWriteGuard;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class SessionGrantService {
    public static final String SOURCE_SESSION = "session";
    public static final String SOURCE_WORKSPACE = "workspace";
    public static final String SOURCE_BINDING = "binding";
    public static final String SOURCE_PERMISSION = "permission";
    public static final String TOOL_MODE_NONE = "none";
    public static final String TOOL_MODE_WORKSPACE = "workspace";
    private final SessionGrantRepository grants;
    private final ChatRunGrantRepository runGrants;
    private final SessionRepository sessions;
    private final SessionService sessionService;
    private final SessionConfigWriteGuard writeGuard;
    private final SessionGrantPools pools;
    private final SessionGrantValidator validator;
    private final AuditLogger audit;
    private final ObjectMapper json;
    public SessionGrantService(SessionGrantRepository grants,
                               ChatRunGrantRepository runGrants,
                               SessionRepository sessions,
                               SessionService sessionService,
                               SessionConfigWriteGuard writeGuard,
                               SessionGrantPools pools,
                               SessionGrantValidator validator,
                               AuditLogger audit,
                               ObjectMapper json) {
        this.grants = grants;
        this.runGrants = runGrants;
        this.sessions = sessions;
        this.sessionService = sessionService;
        this.writeGuard = writeGuard;
        this.pools = pools;
        this.validator = validator;
        this.audit = audit;
        this.json = json;
    }
    public record Selection(List<String> mcpServers, List<String> toolNames,
                            List<UUID> skillIds, List<UUID> credentialIds) {
    }
    public record GrantView(String sessionId, long revision,
                            List<String> mcpServers, List<String> toolNames,
                            List<UUID> skillIds, List<UUID> credentialIds,
                            Sources sources, Available available,
                            FileRoot fileRoot, String toolMode, List<String> diagnostics) {
    }
    public record Sources(String mcpServers, String toolNames, String skillIds,
                          String credentialIds) {
    }
    public record Available(List<String> mcpServers, List<UUID> skillIds,
                            List<UUID> credentialIds) {
    }
    public record FileRoot(String rootId, String source) {
    }
    public record ToolModeResolution(String mode, String source, String reason) {
    }
    public record GrantLimits(Set<String> servers, Set<String> tools, Set<String> templateTools,
                              Set<UUID> skillIds, Set<UUID> credentialIds, boolean restricted) {
    }
    public record FrozenGrant(String sessionId, long revision, JsonNode document) {
    }
    @Transactional(readOnly = true)
    public GrantView read(String sessionId, String userId, String workspaceId) {
        return view(sessionService.requireReadable(sessionId, userId, workspaceId));
    }
    @Transactional
    public GrantView write(String sessionId, String userId, String workspaceId,
                           Selection selection, String expectedRevision) {
        writeGuard.require(userId, workspaceId, sessionId);
        Session session = sessionService.requireReadable(sessionId, userId, workspaceId);
        SessionGrantRow row = grants.findById(UUID.fromString(sessionId)).orElse(null);
        long current = row == null ? 0L : row.getRevision();
        if (expectedRevision == null || expectedRevision.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "If-Match (or body.revision) is required to prevent a lost update");
        }
        if (SessionGrantJson.parseRevision(expectedRevision) != current) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_GRANT_STALE",
                    "The Session grant changed; reload and retry");
        }
        Selection next = selection == null ? new Selection(null, null, null, null) : selection;
        Resolution resolution = resolve(session, next, current + 1, false, null);
        validator.validate(session, next, resolution.mcpServers());
        if (row == null) {
            row = new SessionGrantRow();
            row.setSessionId(session.getId());
        }
        row.setRevision(current + 1);
        row.setMcpServers(encode(next.mcpServers()));
        row.setToolNames(encode(next.toolNames()));
        row.setSkillIds(encode(next.skillIds()));
        row.setCredentialIds(encode(next.credentialIds()));
        row.setUpdatedBy(SessionGrantJson.uuidOrNull(userId));
        grants.save(row);
        audit.recordDurableChange(userId, workspaceId, "session_grant_updated",
                "session_grant", sessionId, "revision=" + row.getRevision());
        return view(session);
    }
    @Transactional(readOnly = true)
    public FrozenGrant requireAdmissible(String sessionId, String userId, String workspaceId,
                                         String principalId, String provider, String model) {
        Session session = sessionService.requireCurrent(sessionId, userId, workspaceId);
        SessionGrantRow row = grants.findById(session.getId()).orElse(null);
        Selection stored = stored(row);
        Resolution resolution = resolve(session, stored, row == null ? 0L : row.getRevision(),
                false, null);
        validator.validate(session, stored, resolution.mcpServers());
        validator.requireModelAllowed(principalId, provider, model);
        return new FrozenGrant(sessionId, resolution.revision(),
                frozenDocument(session, resolution));
    }
    @Transactional
    public FrozenGrant freezeForRun(String runId, String sessionId, UUID principalId) {
        UUID run = SessionGrantJson.requireUuid(runId, "runId");
        ChatRunGrantRow existing = runGrants.findById(run).orElse(null);
        if (existing != null) {
            return new FrozenGrant(sessionId, existing.getRevision(), existing.getGrantDocument());
        }
        Session session = sessions.findById(SessionGrantJson.requireUuid(sessionId, "sessionId"))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND",
                        "Session not found"));
        SessionGrantRow row = grants.findById(session.getId()).orElse(null);
        Resolution resolution = resolve(session, stored(row), row == null ? 0L : row.getRevision(),
                principalId != null, principalId);
        JsonNode document = frozenDocument(session, resolution);
        ChatRunGrantRow frozen = new ChatRunGrantRow();
        frozen.setRunId(run);
        frozen.setSessionId(session.getId());
        frozen.setRevision(resolution.revision());
        frozen.setGrantDocument(document);
        frozen.setFrozenAt(Instant.now());
        runGrants.save(frozen);
        return new FrozenGrant(sessionId, resolution.revision(), document);
    }
    @Transactional(readOnly = true)
    public Optional<JsonNode> frozen(String runId) {
        UUID run = SessionGrantJson.uuidOrNull(runId);
        return run == null ? Optional.empty()
                : runGrants.findById(run).map(ChatRunGrantRow::getGrantDocument);
    }
    @Transactional(readOnly = true)
    public Optional<GrantLimits> limits(String runId, String sessionId) {
        Optional<JsonNode> frozen = frozen(runId);
        if (frozen.isPresent()) {
            return Optional.of(limitsOf(frozen.get()));
        }
        if (runId != null && !runId.isBlank()) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_GRANT_NOT_FROZEN",
                    "This Run has no frozen Session grant; the call is refused");
        }
        UUID session = SessionGrantJson.uuidOrNull(sessionId);
        if (session == null) {
            return Optional.empty();
        }
        SessionGrantRow row = grants.findById(session).orElse(null);
        if (row == null) {
            return Optional.empty();
        }
        Session live = sessions.findById(row.getSessionId()).orElse(null);
        if (live == null) {
            return Optional.empty();
        }
        return Optional.of(limitsOf(frozenDocument(live,
                resolve(live, stored(row), row.getRevision(), true, null))));
    }
    @Transactional(readOnly = true)
    public Optional<Set<UUID>> allowedSkillIds(String runId, String sessionId) {
        return limits(runId, sessionId).map(GrantLimits::skillIds);
    }
    public boolean allowsTool(GrantLimits limits, String issuedToolName, String serverName) {
        if (limits == null || !limits.restricted()) {
            return true;
        }
        if (serverName == null || serverName.isBlank()) {
            return false;
        }
        if (limits.servers() != null && !limits.servers().contains(serverName)) {
            return false;
        }
        if (limits.tools() != null && !limits.tools().contains(issuedToolName)) {
            return false;
        }
        return limits.templateTools() == null || limits.templateTools().contains(issuedToolName);
    }
    public boolean allowsCredential(GrantLimits limits, UUID credentialId) {
        return limits == null || !limits.restricted() || limits.credentialIds() == null
                || limits.credentialIds().contains(credentialId);
    }
    public boolean allowsSkill(GrantLimits limits, UUID skillId) {
        return limits == null || !limits.restricted() || limits.skillIds().contains(skillId);
    }
    @Transactional(readOnly = true)
    public ToolModeResolution effectiveToolMode(String sessionId, String userId, String workspaceId) {
        return effectiveToolMode(sessionId, userId, workspaceId, null);
    }
    @Transactional(readOnly = true)
    public ToolModeResolution effectiveToolMode(String sessionId, String userId, String workspaceId,
                                                UUID principalId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return new ToolModeResolution(TOOL_MODE_NONE, "no_workspace",
                    "A workspace-less Session has no tool face");
        }
        Session session = sessionService.requireCurrent(sessionId, userId, workspaceId);
        SessionGrantRow row = grants.findById(session.getId()).orElse(null);
        return new ToolModeResolution(toolModeForSession(session),
                row == null ? SOURCE_WORKSPACE : SOURCE_SESSION,
                row == null ? "workspace_default" : "session_grant");
    }
    private record Resolution(long revision, List<String> mcpServers, List<String> toolNames,
                              List<UUID> skillIds, List<UUID> credentialIds,
                              String serverSource, String skillSource, String credentialSource,
                              Set<String> templateTools, boolean templateToolRestricted) {
    }
    private Selection stored(SessionGrantRow row) {
        if (row == null) {
            return new Selection(null, null, null, null);
        }
        return new Selection(SessionGrantJson.strings(row.getMcpServers()),
                SessionGrantJson.strings(row.getToolNames()),
                SessionGrantJson.uuids(row.getSkillIds()),
                SessionGrantJson.uuids(row.getCredentialIds()));
    }
    private Resolution resolve(Session session, Selection stored, long revision, boolean narrow,
                               UUID principalOverride) {
        UUID workspaceId = SessionGrantJson.uuidOrNull(session.getWorkspaceId());
        UUID userId = SessionGrantJson.uuidOrNull(session.getUserId());
        UUID principalId = principalOverride == null ? pools.sessionPrincipal(session) : principalOverride;
        boolean narrowToPrincipal = principalOverride != null;
        List<String> pool = pools.workspacePool(workspaceId);
        List<UUID> bound = pools.skillsAfterTemplateBaseline(
                pools.boundSkillIds(principalId, userId, workspaceId), principalId, userId, workspaceId);
        SessionGrantPools.ToolBaseline baseline = pools.toolBaseline(principalId);
        List<String> mcpServers = stored.mcpServers() == null
                ? new ArrayList<>(pool) : new ArrayList<>(stored.mcpServers());
        if ((narrow || narrowToPrincipal) && baseline.serverRestricted()) {
            mcpServers.removeIf(name -> !baseline.servers().contains(name));
        }
        if ((narrow || narrowToPrincipal) && !mcpServers.isEmpty()) {
            Set<String> poolSet = Set.copyOf(pool);
            mcpServers.removeIf(name -> !poolSet.contains(name));
        }
        List<String> toolNames = stored.toolNames() == null ? null
                : new ArrayList<>(stored.toolNames());
        if ((narrow || narrowToPrincipal) && toolNames != null && baseline.toolRestricted()) {
            toolNames.removeIf(name -> !baseline.tools().contains(name));
        }
        List<UUID> skillIds;
        if (stored.skillIds() == null) {
            skillIds = new ArrayList<>(bound);
        } else if (narrowToPrincipal) {
            Set<UUID> boundSet = Set.copyOf(bound);
            skillIds = stored.skillIds().stream().filter(boundSet::contains).toList();
        } else {
            skillIds = new ArrayList<>(stored.skillIds());
        }
        List<UUID> credentialIds = stored.credentialIds() == null ? null
                : new ArrayList<>(stored.credentialIds());
        return new Resolution(revision, List.copyOf(mcpServers),
                toolNames == null ? null : List.copyOf(toolNames),
                List.copyOf(new LinkedHashSet<>(skillIds)),
                credentialIds == null ? null : List.copyOf(credentialIds),
                stored.mcpServers() == null ? SOURCE_WORKSPACE : SOURCE_SESSION,
                stored.skillIds() == null ? SOURCE_BINDING : SOURCE_SESSION,
                stored.credentialIds() == null ? SOURCE_PERMISSION : SOURCE_SESSION,
                baseline.tools(), baseline.toolRestricted());
    }
    private JsonNode frozenDocument(Session session, Resolution resolution) {
        ObjectNode document = SessionGrantJson.object(json);
        document.put("version", 1);
        document.put("sessionId", session.getId() == null ? "" : session.getId().toString());
        document.put("revision", resolution.revision());
        document.put("frozenAt", Instant.now().toString());
        SessionGrantJson.putArrayOrNull(json, document, "mcpServers", resolution.mcpServers());
        SessionGrantJson.putArrayOrNull(json, document, "toolNames", resolution.toolNames());
        SessionGrantJson.putArrayOrNull(json, document, "templateToolNames",
                resolution.templateToolRestricted()
                        ? new ArrayList<>(resolution.templateTools()) : null);
        SessionGrantJson.putArrayOrNull(json, document, "skillIds",
                resolution.skillIds().stream().map(UUID::toString).toList());
        SessionGrantJson.putArrayOrNull(json, document, "credentialIds",
                resolution.credentialIds() == null ? null
                        : resolution.credentialIds().stream().map(UUID::toString).toList());
        ObjectNode sources = document.putObject("sources");
        sources.put("mcpServers", resolution.serverSource());
        sources.put("toolNames", resolution.toolNames() == null ? SOURCE_WORKSPACE : SOURCE_SESSION);
        sources.put("skillIds", resolution.skillSource());
        sources.put("credentialIds", resolution.credentialSource());
        FileRoot root = fileRoot(session);
        ObjectNode file = document.putObject("fileRoot");
        file.put("rootId", root.rootId() == null ? "" : root.rootId());
        file.put("source", root.source() == null ? "" : root.source());
        return document;
    }
    private GrantLimits limitsOf(JsonNode document) {
        return new GrantLimits(
                new LinkedHashSet<>(SessionGrantJson.texts(document.path("mcpServers"))),
                document.path("toolNames").isArray()
                        ? new LinkedHashSet<>(SessionGrantJson.texts(document.path("toolNames"))) : null,
                document.path("templateToolNames").isArray()
                        ? new LinkedHashSet<>(SessionGrantJson.texts(document.path("templateToolNames")))
                        : null,
                new LinkedHashSet<>(SessionGrantJson.uuids(document.path("skillIds"))),
                document.path("credentialIds").isArray()
                        ? new LinkedHashSet<>(SessionGrantJson.uuids(document.path("credentialIds")))
                        : null,
                true);
    }
    private GrantView view(Session session) {
        SessionGrantRow row = grants.findById(session.getId()).orElse(null);
        Selection stored = stored(row);
        Resolution resolution = resolve(session, stored, row == null ? 0L : row.getRevision(),
                true, null);
        UUID workspaceId = SessionGrantJson.uuidOrNull(session.getWorkspaceId());
        UUID userId = SessionGrantJson.uuidOrNull(session.getUserId());
        UUID principalId = pools.sessionPrincipal(session);
        List<String> pool = pools.workspacePool(workspaceId);
        List<UUID> skills = pools.skillsAfterTemplateBaseline(
                pools.boundSkillIds(principalId, userId, workspaceId), principalId, userId, workspaceId);
        List<UUID> credentials = pools.usableCredentialIds(principalId, session.getUserId(), workspaceId);
        List<String> diagnostics = new ArrayList<>();
        if (row == null) {
            diagnostics.add("grant_inherits_workspace");
        }
        if (resolution.mcpServers().isEmpty() && !pool.isEmpty()) {
            diagnostics.add("mcp_servers_narrowed_to_empty");
        }
        if (resolution.skillIds().isEmpty() && !skills.isEmpty()) {
            diagnostics.add("skills_narrowed_to_empty");
        }
        String toolMode = toolModeForSession(session);
        return new GrantView(session.getId().toString(), row == null ? 0L : row.getRevision(),
                resolution.mcpServers(), resolution.toolNames(), resolution.skillIds(),
                resolution.credentialIds(),
                new Sources(resolution.serverSource(),
                        resolution.toolNames() == null ? SOURCE_WORKSPACE : SOURCE_SESSION,
                        resolution.skillSource(), resolution.credentialSource()),
                new Available(pool, skills, credentials), fileRoot(session),
                toolMode, List.copyOf(diagnostics));
    }
    private static String toolModeForSession(Session session) {
        String workspaceId = session.getWorkspaceId();
        return workspaceId == null || workspaceId.isBlank()
                ? TOOL_MODE_NONE : TOOL_MODE_WORKSPACE;
    }
    private FileRoot fileRoot(Session session) {
        if (session.getWorkingRootId() != null) {
            return new FileRoot(session.getWorkingRootId().toString(), "session");
        }
        return new FileRoot(null, "workspace_default");
    }
    private JsonNode encode(List<?> values) {
        return values == null ? null : SessionGrantJson.array(json, values);
    }
}
