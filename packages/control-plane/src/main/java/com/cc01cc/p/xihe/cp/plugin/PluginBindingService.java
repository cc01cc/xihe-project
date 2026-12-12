package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.event.WorkspaceEventManager;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.PluginBindingAuthorization;
import com.cc01cc.p.xihe.cp.policy.PluginBindingAuthorization.GrantRow;
import com.cc01cc.p.xihe.cp.policy.PluginBindingGrantWriter;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class PluginBindingService {
    private static final Logger log = LoggerFactory.getLogger(PluginBindingService.class);
    private static final String ACTION_CREATE = "plugin.binding.create";
    private static final String ACTION_UPDATE = "plugin.binding.update";
    private static final String ACTION_DELETE = "plugin.binding.delete";
    private static final String ACTION_ATTACH = "plugin.binding.attach";
    private static final String ACTION_DETACH = "plugin.binding.detach";
    private static final String EVENT_REASON_ATTACH = "attach";
    private static final String EVENT_REASON_DETACH = "detach";
    private static final String ATOM_INVOKE = "plugin:invoke";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final PluginBindingRepository bindings;
    private final SessionPluginBindingRepository attachments;
    private final PluginRepository plugins;
    private final SessionRepository sessions;
    private final AuditLogger auditLogger;
    private final AuthorizationGrantRepository grants;
    private final PluginBindingGrantWriter grantWriter;
    private final PluginIndexDdlExecutor indexDdl;
    private final WorkspaceEventManager events;
    public PluginBindingService(PluginBindingRepository bindings,
            SessionPluginBindingRepository attachments, PluginRepository plugins,
            SessionRepository sessions, AuditLogger auditLogger,
            AuthorizationGrantRepository grants, PluginBindingGrantWriter grantWriter,
            PluginIndexDdlExecutor indexDdl, WorkspaceEventManager events) {
        this.bindings = bindings;
        this.attachments = attachments;
        this.plugins = plugins;
        this.sessions = sessions;
        this.auditLogger = auditLogger;
        this.grants = grants;
        this.grantWriter = grantWriter;
        this.indexDdl = indexDdl;
        this.events = events;
    }
    private UUID requireBindAtom(String workspaceId, String actorUserId) {
        UUID workspace = requireWorkspace(workspaceId);
        String required = PluginBindingAuthorization
                .requiredAtom(PluginBindingAuthorization.Op.BIND_TO_WORKSPACE);
        List<GrantRow> held = grantRows(subject(actorUserId), workspace);
        PluginBindingAuthorization.Decision decision;
        try {
            decision = PluginBindingAuthorization.require(held, required);
        } catch (CpApiException denied) {
            log.warn("plugin binding write denied actor={} workspace={} atom={} holds={}",
                    actorUserId, workspace, required, held.size());
            throw denied;
        }
        log.debug("plugin binding atom granted actor={} workspace={} atom={} matchedSource={}",
                actorUserId, workspace, required, decision.matchedSource());
        return workspace;
    }
    private List<GrantRow> grantRows(UUID subjectId, UUID workspace) {
        List<GrantRow> held = new ArrayList<>();
        for (AuthorizationGrant grant : grants.findScopedGrants(AuthzContext.SUBJECT_USER,
                subjectId, GrantSources.EVALUATION_SOURCES, workspace)) {
            JsonNode permissions = grant.getPermissions();
            if (permissions == null || !permissions.isArray()) {
                continue;
            }
            for (JsonNode permission : permissions) {
                String actionClass = permission.path("actionClass").asText(null);
                if (actionClass != null && !actionClass.isBlank()) {
                    held.add(new GrantRow(actionClass, grant.getSource(), null));
                }
            }
        }
        return held;
    }
    private static UUID subject(String actorUserId) {
        if (actorUserId == null || actorUserId.isBlank()) {
            throw new CpApiException(HttpStatus.FORBIDDEN,
                    PluginBindingAuthorization.CODE_PLUGIN_GRANT_DENIED,
                    "no authenticated principal in the request context");
        }
        try {
            return UUID.fromString(actorUserId.trim());
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.FORBIDDEN,
                    PluginBindingAuthorization.CODE_PLUGIN_GRANT_DENIED,
                    "the request subject is not a user id: " + actorUserId);
        }
    }
    @Transactional(readOnly = true)
    public List<PluginBinding> list(String workspaceId, String state) {
        UUID workspace = requireWorkspace(workspaceId);
        if (state == null || state.isBlank()) {
            return bindings.findByWorkspaceIdOrderByCreatedAtAsc(workspace);
        }
        return bindings.findByWorkspaceIdAndStateOrderByCreatedAtAsc(workspace,
                normalizeState(state));
    }
    @Transactional(readOnly = true)
    public PluginBinding get(String workspaceId, String bindingId) {
        return require(workspaceId, bindingId);
    }
    @Transactional
    public PluginBinding create(String workspaceId, String pluginId, List<String> grantedAtoms,
            String actorUserId) {
        UUID workspace = requireBindAtom(workspaceId, actorUserId);
        if (pluginId == null || pluginId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "pluginId is required");
        }
        Plugin plugin = plugins.findCurrentById(pluginId.trim())
                .orElseThrow(() -> notFound("plugin " + pluginId + " is not installed"));
        if (bindings.findByWorkspaceIdAndPluginId(workspace, plugin.getId()).isPresent()) {
            throw new CpApiException(HttpStatus.CONFLICT, "PLUGIN_CONFLICT",
                    "workspace already binds plugin " + plugin.getId());
        }
        List<String> requested = declaredAtoms(plugin);
        Grant grant = resolveGrant(Plugin.SOURCE_BUILTIN.equals(plugin.getSource()), requested,
                grantedAtoms);
        PluginBindingState initial = Plugin.STATE_ENABLED.equals(plugin.getState())
                ? PluginBindingState.ENABLED
                : PluginBindingState.PENDING;
        PluginBinding binding = new PluginBinding(workspace, plugin, initial,
                atomsNode(grant.atoms()), grant.source());
        bindings.save(binding);
        grantWriter.materialize(AuthzContext.SUBJECT_USER, subject(actorUserId), workspace,
                binding.getId());
        List<String> indexes = indexDdl.applyForBinding(binding.getId(),
                PluginIndexDeclaration.from(plugin.getManifest()), actorUserId,
                workspace.toString());
        audit(ACTION_CREATE, actorUserId, workspace, binding,
                "plugin=" + plugin.getId() + " version=" + plugin.getVersion()
                        + " state=" + initial.wire() + " atoms=" + grant.atoms()
                        + " indexes=" + indexes.size());
        log.info("plugin binding created id={} plugin={} workspace={} state={}", binding.getId(),
                plugin.getId(), workspace, initial.wire());
        return binding;
    }
    @Transactional
    public PluginBinding update(String workspaceId, String bindingId, String state,
            List<String> grantedAtoms, String actorUserId) {
        UUID workspace = requireBindAtom(workspaceId, actorUserId);
        PluginBinding binding = require(workspace, bindingId);
        boolean changed = false;
        if (grantedAtoms != null) {
            Plugin version = plugins.findVersion(binding.getPluginId(), binding.getDigest())
                    .orElseThrow(() -> notFound("plugin " + binding.getPluginId()
                            + " has no version row " + binding.getDigest()));
            Grant grant = resolveGrant(Plugin.SOURCE_BUILTIN.equals(version.getSource()),
                    declaredAtoms(version), grantedAtoms);
            binding.replaceGrantedAtoms(atomsNode(grant.atoms()),
                    PluginBinding.GRANT_SOURCE_BINDING);
            changed = true;
        }
        if (state != null) {
            PluginBindingState next = PluginBindingState.parseOperatorState(state);
            if (next == PluginBindingState.ENABLED) {
                requirePluginEnabled(binding);
            }
            binding.setState(next);
            changed = true;
        }
        if (!changed) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "provide state and/or grantedAtoms");
        }
        bindings.save(binding);
        grantWriter.refresh(binding.getWorkspaceId(), binding.getId(),
                AuthzContext.SUBJECT_USER, subject(actorUserId));
        audit(ACTION_UPDATE, actorUserId, binding.getWorkspaceId(), binding,
                "state=" + binding.state().wire() + " atoms=" + binding.grantedAtomList());
        return binding;
    }
    @Transactional
    public void delete(String workspaceId, String bindingId, String actorUserId) {
        UUID workspace = requireBindAtom(workspaceId, actorUserId);
        PluginBinding binding = require(workspace, bindingId);
        long attached = attachments.countByBindingId(binding.getId());
        int indexesDropped = indexDdl.dropForBinding(binding.getId());
        bindings.delete(binding);
        int revoked = grantWriter.revoke(binding.getId());
        audit(ACTION_DELETE, actorUserId, binding.getWorkspaceId(), binding,
                "plugin=" + binding.getPluginId() + " sessions_detached=" + attached
                        + " grants_revoked=" + revoked + " indexes_dropped=" + indexesDropped);
        log.info("plugin binding deleted id={} plugin={} attached_sessions={} grants_revoked={}",
                binding.getId(), binding.getPluginId(), attached, revoked);
    }
    @Transactional(readOnly = true)
    public AuthorizationSummary authorization(String workspaceId, String bindingId) {
        PluginBinding binding = require(workspaceId, bindingId);
        List<String> requested = requestedAtoms(binding);
        List<String> granted = binding.grantedAtomList();
        List<String> effective = new ArrayList<>();
        List<AtomSource> sources = new ArrayList<>();
        for (String atom : requested) {
            boolean isGranted = granted.contains(atom);
            if (isGranted) {
                effective.add(atom);
                sources.add(new AtomSource(atom, binding.grantSource()));
            }
        }
        return new AuthorizationSummary(binding.getId(), requested, granted, effective, sources);
    }
    @Transactional(readOnly = true)
    public Detail detail(PluginBinding binding) {
        List<String> requested = requestedAtoms(binding);
        List<String> granted = binding.grantedAtomList();
        List<String> effective = requested.stream().filter(granted::contains).toList();
        String source = plugins.findVersion(binding.getPluginId(), binding.getDigest())
                .map(Plugin::getSource)
                .orElse(null);
        return new Detail(source, requested, effective);
    }
    @Transactional(readOnly = true)
    public List<SessionPluginBinding> listSession(String workspaceId, String sessionId) {
        Session session = requireSession(workspaceId, sessionId);
        return attachments.findBySessionIdAndDetachedAtIsNullOrderByAttachedAtAsc(session.getId());
    }
    @Transactional(readOnly = true)
    public List<SessionView> listSessionViews(String workspaceId, String sessionId) {
        List<SessionView> views = new ArrayList<>();
        for (SessionPluginBinding attachment : listSession(workspaceId, sessionId)) {
            JsonNode snapshot = attachment.getSnapshot();
            views.add(new SessionView(attachment.getBindingId(),
                    snapshot.path("pluginId").asText(null),
                    snapshot.path("version").asText(null),
                    snapshot.path("digest").asText(null),
                    snapshot.path("state").asText(null),
                    attachment.getRevision(), attachment.getAttachedAt()));
        }
        return views;
    }
    @Transactional
    public AttachResult attach(String workspaceId, String sessionId, String bindingId,
            String actorUserId) {
        UUID workspace = requireBindAtom(workspaceId, actorUserId);
        Session session = requireSession(workspace, sessionId);
        PluginBinding binding = require(workspace, bindingId);
        PluginBindingState state = binding.state();
        if (state == PluginBindingState.DISABLED || state == PluginBindingState.PENDING) {
            throw new CpApiException(HttpStatus.CONFLICT, "PLUGIN_CONFLICT",
                    "binding " + binding.getId() + " is " + state.wire()
                            + "; enable it before attaching it to a session");
        }
        Optional<SessionPluginBinding> existing =
                attachments.findBySessionIdAndBindingId(session.getId(), binding.getId());
        SessionPluginBinding attachment;
        boolean created = false;
        boolean catalogChanged;
        if (existing.isPresent() && existing.get().isActive()) {
            attachment = existing.get();
            catalogChanged = false;
        } else if (existing.isPresent()) {
            attachment = existing.get();
            attachment.reattach(snapshot(binding), nextCatalogRevision(session));
            attachments.save(attachment);
            catalogChanged = true;
        } else {
            attachment = new SessionPluginBinding(session.getId(), binding.getId(),
                    snapshot(binding), nextCatalogRevision(session));
            attachments.save(attachment);
            created = true;
            catalogChanged = true;
        }
        audit(ACTION_ATTACH, actorUserId, binding.getWorkspaceId(), binding,
                "session=" + session.getId() + " revision=" + attachment.getRevision()
                        + " created=" + created);
        int catalogVersion = attachments.maxRevision(session.getId());
        log.info("plugin binding attached binding={} session={} revision={} catalogVersion={}",
                binding.getId(), session.getId(), attachment.getRevision(), catalogVersion);
        if (catalogChanged) {
            publishCatalogChanged(binding.getWorkspaceId(), EVENT_REASON_ATTACH);
        }
        return new AttachResult(binding.getId(), attachment.getRevision(), catalogVersion, true);
    }
    @Transactional
    public void detach(String workspaceId, String sessionId, String bindingId,
            String actorUserId) {
        UUID workspace = requireBindAtom(workspaceId, actorUserId);
        Session session = requireSession(workspace, sessionId);
        PluginBinding binding = require(workspace, bindingId);
        Optional<SessionPluginBinding> existing =
                attachments.findBySessionIdAndBindingId(session.getId(), binding.getId());
        if (existing.isEmpty() || !existing.get().isActive()) {
            return;
        }
        SessionPluginBinding attachment = existing.get();
        attachment.detach(nextCatalogRevision(session));
        attachments.save(attachment);
        int catalogVersion = attachments.maxRevision(session.getId());
        audit(ACTION_DETACH, actorUserId, binding.getWorkspaceId(), binding,
                "session=" + session.getId() + " revision=" + attachment.getRevision()
                        + " catalogVersion=" + catalogVersion);
        log.info("plugin binding detached binding={} session={} revision={} catalogVersion={}",
                binding.getId(), session.getId(), attachment.getRevision(), catalogVersion);
        publishCatalogChanged(binding.getWorkspaceId(), EVENT_REASON_DETACH);
    }
    private int nextCatalogRevision(Session session) {
        return attachments.maxRevision(session.getId()) + 1;
    }
    private void publishCatalogChanged(UUID workspaceId, String reason) {
        Runnable publish = () -> events.publishPluginBindingChanged(workspaceId.toString(), reason);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publish.run();
                }
            });
        } else {
            publish.run();
        }
    }
    private static Grant resolveGrant(boolean builtin, List<String> requested,
            List<String> requestedGrant) {
        List<String> atoms;
        String source;
        if (requestedGrant == null || requestedGrant.isEmpty()) {
            if (!builtin) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "PLUGIN_GRANT_DENIED",
                        "third-party plugins must be granted atoms explicitly");
            }
            atoms = requested.contains(ATOM_INVOKE) ? List.of(ATOM_INVOKE) : List.of();
            source = PluginBinding.GRANT_SOURCE_DEFAULT;
        } else {
            Set<String> unique = new LinkedHashSet<>(
                    requestedGrant.stream().map(atom -> atom.trim()).toList());
            if (unique.isEmpty() || unique.contains("")) {
                throw invalid("grantedAtoms must not contain blank atoms");
            }
            List<String> undeclared = unique.stream().filter(atom -> !requested.contains(atom))
                    .toList();
            if (!undeclared.isEmpty()) {
                throw invalid("grantedAtoms not requested by the manifest: " + undeclared);
            }
            atoms = List.copyOf(unique);
            source = PluginBinding.GRANT_SOURCE_BINDING;
        }
        return new Grant(atoms, source);
    }
    private static List<String> declaredAtoms(Plugin plugin) {
        return atoms(plugin.getManifest());
    }
    private List<String> requestedAtoms(PluginBinding binding) {
        return plugins.findVersion(binding.getPluginId(), binding.getDigest())
                .map(PluginBindingService::declaredAtoms)
                .orElseGet(binding::grantedAtomList);
    }
    private static List<String> atoms(JsonNode manifest) {
        List<String> atoms = new ArrayList<>();
        JsonNode declared = manifest == null ? null : manifest.path("requestedAtoms");
        if (declared != null && declared.isArray()) {
            declared.forEach(atom -> atoms.add(atom.asText()));
        }
        return List.copyOf(atoms);
    }
    private static JsonNode atomsNode(List<String> atoms) {
        ArrayNode node = MAPPER.createArrayNode();
        atoms.forEach(node::add);
        return node;
    }
    private JsonNode snapshot(PluginBinding binding) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("bindingId", binding.getId().toString());
        node.put("pluginId", binding.getPluginId());
        node.put("version", binding.getVersion());
        node.put("digest", binding.getDigest());
        node.put("state", binding.state().wire());
        return node;
    }
    private void requirePluginEnabled(PluginBinding binding) {
        Plugin plugin = plugins.findVersion(binding.getPluginId(), binding.getDigest())
                .orElseThrow(() -> notFound("plugin " + binding.getPluginId()
                        + " has no version row " + binding.getDigest()));
        if (!Plugin.STATE_ENABLED.equals(plugin.getState())) {
            throw new CpApiException(HttpStatus.CONFLICT, "PLUGIN_CONFLICT",
                    "plugin " + plugin.getId() + " is " + plugin.getState()
                            + "; enable the plugin before enabling its binding");
        }
    }
    private PluginBinding require(String workspaceId, String bindingId) {
        return require(requireWorkspace(workspaceId), bindingId);
    }
    private PluginBinding require(UUID workspace, String bindingId) {
        UUID id = parseUuid(bindingId, "binding");
        Optional<PluginBinding> found = bindings.findById(id);
        if (found.isEmpty()) {
            throw notFound("binding " + bindingId + " does not exist");
        }
        PluginBinding binding = found.get();
        if (!binding.getWorkspaceId().equals(workspace)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "PLUGIN_GRANT_DENIED",
                    "binding " + bindingId + " belongs to another workspace");
        }
        return binding;
    }
    private Session requireSession(String workspaceId, String sessionId) {
        return requireSession(requireWorkspace(workspaceId), sessionId);
    }
    private Session requireSession(UUID workspace, String sessionId) {
        UUID id = parseUuid(sessionId, "session");
        Session session = sessions.findById(id)
                .orElseThrow(() -> notFound("session " + sessionId + " does not exist"));
        if (session.getWorkspaceId() == null
                || !session.getWorkspaceId().equalsIgnoreCase(workspace.toString())) {
            throw notFound("session " + sessionId + " does not exist");
        }
        return session;
    }
    private static UUID requireWorkspace(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "PLUGIN_GRANT_DENIED",
                    "plugin bindings are workspace-scoped; send X-Workspace-Id");
        }
        return parseUuid(workspaceId, "workspace");
    }
    private static UUID parseUuid(String value, String kind) {
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw notFound(kind + " " + value + " does not exist");
        }
    }
    private static String normalizeState(String state) {
        return state.trim().toLowerCase(Locale.ROOT);
    }
    private void audit(String action, String actorUserId, UUID workspaceId, PluginBinding binding,
            String detail) {
        auditLogger.recordDurableChange(actorUserId,
                workspaceId == null ? null : workspaceId.toString(), action, "plugin_binding",
                binding.getId().toString(), detail);
    }
    private static CpApiException notFound(String detail) {
        return new CpApiException(HttpStatus.NOT_FOUND, "PLUGIN_NOT_FOUND", detail);
    }
    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                PluginManifestValidator.ERROR_CODE, detail);
    }
    private record Grant(List<String> atoms, String source) {}
    public record AuthorizationSummary(UUID bindingId, List<String> requestedAtoms,
            List<String> grantedAtoms, List<String> effectiveAtoms, List<AtomSource> sources) {}
    public record Detail(String source, List<String> requestedAtoms, List<String> effectiveAtoms) {}
    public record AtomSource(String atom, String source) {}
    public record AttachResult(UUID bindingId, int revision, int catalogVersion,
            boolean effectiveNextTurn) {}
    public record SessionView(UUID bindingId, String pluginId, String version, String digest,
            String state, int revision, Instant attachedAt) {}
}
