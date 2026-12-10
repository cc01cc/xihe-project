package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.proxy.ProxyExitKind;
import com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService;
import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import com.cc01cc.p.xihe.cp.config.ConfigLayerBoundsService;
import com.cc01cc.p.xihe.cp.config.ConfigEffectiveBounds;
import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry;
import com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.service.SessionGrantContinuationService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspacePermissionRootsService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkingRootService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

/**
 * DEV-017 §4 (task-1521): freezes the four facts a Run is admitted with.
 *
 * <p>Today's admission snapshot covers the template and the connection only. The Session's
 * configuration was not carried at all, so a configuration edit that landed while a Run was in
 * flight could silently change what that Run did. This component fills the remaining three
 * columns and the fingerprint, so the binding gate can compare against what was frozen instead of
 * re-reading the live Session (requirement 4).</p>
 *
 * <p>Everything here is a <b>copy of data that already exists</b>: the Session document produced by
 * {@code SessionConfigSnapshotService}, the per-hop binding atoms that the policy layer already
 * evaluates, and the four model columns that admission validated. No second resolution engine is
 * introduced — a Run snapshot and its Session snapshot stay comparable key by key.</p>
 */
@Component
public class RunConfigFreeze {

    private static final Logger logger = LoggerFactory.getLogger(RunConfigFreeze.class);
    private static final String FINGERPRINT_PREFIX = "sha256:";

    private final WorkspaceAgentRepository workspaceAgents;
    private final SessionParticipantRepository sessionParticipants;
    private final GrantPrincipalPathResolver principalPaths;
    private final WorkspacePermissionRootsService permissionRoots;
    private final ObjectMapper objectMapper;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SessionConfigSnapshotService sessionSnapshots;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ConfigLayerBoundsService boundsService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ConfigKeyRegistry registry;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProxyPolicyService proxyPolicies;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProviderConnectionService providerConnections;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatRunRepository chatRuns;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkingRootService workingRoots;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SessionGrantContinuationService sessionGrants;

    public RunConfigFreeze(WorkspaceAgentRepository workspaceAgents,
                           SessionParticipantRepository sessionParticipants,
                           GrantPrincipalPathResolver principalPaths,
                           WorkspacePermissionRootsService permissionRoots,
                           ObjectMapper objectMapper) {
        this.workspaceAgents = workspaceAgents;
        this.sessionParticipants = sessionParticipants;
        this.principalPaths = principalPaths;
        this.permissionRoots = permissionRoots;
        this.objectMapper = objectMapper;
    }

    /**
     * Writes all four frozen facts onto the Run row. Called inside the admission
     * transaction, before
     * the insert, exactly like the existing template/skills/plugin captures.
     */
    public void freeze(ChatRun run, Session session, String provider, String model,
                       String providerConnectionId, Long connectionRevision, boolean bound,
                       SessionParticipantService.Responder responder) {
        run.setConfigSnapshot(admissionSnapshot(session));
        run.setTemplateVersion(session.getContextTemplateVersion());
        run.setModelBindingFingerprint(
                fingerprint(provider, model, providerConnectionId, connectionRevision));
        run.setPermissionSnapshot(permissionPath(run, session, !bound, responder));
        freezeWorkingRoot(run, session);
        PinnedSnapshotBinder.bind(run, providerConnections, providerConnectionId, connectionRevision);
        assertFrozenAgrees(run, providerConnectionId, connectionRevision);
    }

    /**
     * D-2019: copy the Provider connection choice and resolve the three-layer policy into the
     * Run's immutable {@code provider_connection} freeze row. This must run after the ChatRun
     * insert (the freeze row has a FK to {@code chat_runs}) but still inside the admission
     * transaction, so a failed freeze rolls the Run back instead of admitting an unfrozen Run.
     */
    public void freezeProxy(ChatRun run, String providerConnectionId) {
        if (providerConnectionId == null || providerConnectionId.isBlank()) {
            return;
        }
        if (proxyPolicies == null || providerConnections == null) {
            throw new IllegalStateException("provider proxy freeze services are unavailable");
        }
        UUID runId = run == null ? null : run.getId();
        UUID sessionId = run == null ? null : uuidOrNull(run.getSessionId());
        if (runId == null || sessionId == null) {
            throw new IllegalStateException("provider proxy freeze requires a persisted Run and Session");
        }
        ProxySelection connectionSelection =
                providerConnections.proxySelectionForRun(providerConnectionId);
        proxyPolicies.freezeProviderConnectionRun(
                run.getUserId(), runId, uuidOrNull(run.getWorkspaceId()), sessionId,
                connectionSelection);
    }

    /**
     * Continuation children are admitted directly by their own service rather than through
     * SubmissionPersistence. That service publishes this event before commit, after the child row
     * is durable in the same transaction, so the Run gets its own freeze before AFTER_COMMIT
     * dispatch can observe it.
     */
    @org.springframework.transaction.event.TransactionalEventListener(
            phase = org.springframework.transaction.event.TransactionPhase.BEFORE_COMMIT)
    public void freezeContinuationProxy(ContinuationRunDispatchRequestedEvent event) {
        if (event == null || event.continuationRunId() == null || chatRuns == null) {
            return;
        }
        UUID runId;
        try {
            runId = UUID.fromString(event.continuationRunId());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("continuation Run id is invalid", invalid);
        }
        UUID sourceRunId;
        try {
            sourceRunId = UUID.fromString(event.sourceRunId());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("continuation source Run id is invalid", invalid);
        }
        if (sessionGrants != null) {
            sessionGrants.inheritForRun(event.continuationRunId(), event.sourceRunId());
        }
        if (proxyPolicies == null
                || proxyPolicies.frozenRun(runId, ProxyExitKind.PROVIDER_CONNECTION).isPresent()) {
            return;
        }
        ChatRun child = chatRuns.findById(runId)
                .orElseThrow(() -> new IllegalStateException(
                        "continuation Run is missing before proxy freeze"));
        if (child.getProviderConnectionId() == null || child.getProviderConnectionId().isBlank()) {
            return;
        }
        proxyPolicies.inheritRunFreeze(child.getUserId(), runId, sourceRunId,
                uuidOrNull(child.getWorkspaceId()), ProxyExitKind.PROVIDER_CONNECTION);
    }

    /**
     * task-1860: a Session snapshot is reused only while its recorded bounds map still equals the
     * bounds this instance would resolve now. A changed bound is the one thing that makes the
     * stored effective value stale; an ordinary value edit already rewrites the Session snapshot
     * through SessionConfigWriteService, so it is not re-resolved here.
     */
    JsonNode admissionSnapshot(Session session) {
        JsonNode frozen = session.getConfigSnapshot();
        if (sessionSnapshots == null || boundsService == null || registry == null
                || !boundsStale(frozen, session.getUserId(), session.getWorkspaceId())) {
            return frozen;
        }
        JsonNode refreshed = sessionSnapshots.compute(
                session.getUserId(), session.getWorkspaceId(), session.getId());
        session.setConfigSnapshot(refreshed);
        return refreshed;
    }

    private boolean boundsStale(JsonNode snapshot, String userId, String workspaceId) {
        if (snapshot == null || !snapshot.isObject() || !snapshot.path("bounds").isObject()) {
            return true;
        }
        for (ConfigKeyRegistry.KeyDecl declaration : registry.all()) {
            if (!registry.sessionSurface(declaration.domain(), declaration.topLevelKey())) {
                continue;
            }
            ConfigEffectiveBounds current =
                    boundsService.effective(declaration, uuidOrNull(userId), uuidOrNull(workspaceId));
            String frozenRevision = snapshot.path("bounds").path(declaration.key()).asText("");
            if (!current.revision().equals(frozenRevision)) {
                return true;
            }
        }
        return false;
    }

    private static UUID uuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /**
     * Requirement 4: the two frozen documents and the fingerprint must describe the same binding.
     *
     * <p>{@code contextTemplateSnapshot} is the document admission produced; the fingerprint is
     * derived from the four columns admission settled. If they disagree, admission and persistence
     * resolved different bindings — a drift that would make "API_TYPE_REBIND_REQUIRED reads the
     * snapshot" untrustworthy. A mismatch is recorded on the run's own log line and left visible in
     * the fingerprint column rather than silently overwritten; the Run is already admitted and a
     * freeze failure must not become a "cannot start a run" outage.</p>
     */
    private void assertFrozenAgrees(ChatRun run, String providerConnectionId,
                                    Long connectionRevision) {
        JsonNode template = run.getContextTemplateSnapshot();
        if (template == null || template.isMissingNode() || template.isEmpty()) {
            return;
        }
        String templateConnection = template.path("providerConnectionId").asText("");
        JsonNode templateRevision = template.get("connectionRevision");
        boolean connectionAgrees = providerConnectionId == null
                ? templateConnection.isBlank()
                : providerConnectionId.equals(templateConnection);
        boolean revisionAgrees = connectionRevision == null
                ? templateRevision == null || templateRevision.isNull()
                : templateRevision != null && connectionRevision == templateRevision.asLong();
        if (!connectionAgrees || !revisionAgrees) {
            logger.warn("[LIFECYCLE] service=cp event=run_binding_freeze_drift runId={}"
                            + " templateConnection={} frozenConnection={}"
                            + " templateRevision={} frozenRevision={}",
                    run.getId(), templateConnection, providerConnectionId,
                    templateRevision == null ? "null" : templateRevision.asText(),
                    connectionRevision);
        }
    }

    /**
     * A continuation child continues the Run it continues: all four facts are
     * inherited verbatim, so
     * a binding or configuration change that landed while the parent ran cannot appear mid-chain.
     * Same rule the existing {@code contextTemplateSnapshot}/{@code skillsSnapshot}
     * inheritance states.
     */
    public static void inherit(ChatRun child, ChatRun source) {
        child.setConfigSnapshot(source.getConfigSnapshot());
        child.setPermissionSnapshot(source.getPermissionSnapshot());
        child.setTemplateVersion(source.getTemplateVersion());
        child.setModelBindingFingerprint(source.getModelBindingFingerprint());
        inheritWorkingRoot(child, source);
    }

    /**
     * task-2088: a continuation copies the parent's working-root snapshot verbatim. A parent
     * without a snapshot or whose root path disappeared fails closed; it never re-resolves the
     * Workspace default or Session override.
     */
    private static void inheritWorkingRoot(ChatRun child, ChatRun source) {
        if (source.getWorkingRoot().getRootId() == null
                || source.getWorkingRoot().getHostPath() == null
                || source.getWorkingRoot().getHostPath().isBlank()) {
            throw new CpApiException(HttpStatus.CONFLICT, "WORKING_ROOT_SNAPSHOT_MISSING",
                    "The source Run has no frozen working-root snapshot");
        }
        try {
            if (!Files.isDirectory(Path.of(PathKey.runtimeHostPath(
                    source.getWorkingRoot().getHostPath())))) {
                throw new CpApiException(HttpStatus.CONFLICT, "WORKING_ROOT_UNAVAILABLE",
                        "The source Run's working root is no longer accessible");
            }
        } catch (CpApiException api) {
            throw api;
        } catch (RuntimeException invalidPath) {
            throw new CpApiException(HttpStatus.CONFLICT, "WORKING_ROOT_INVALID",
                    "The source Run's working-root path is invalid");
        }
        child.getWorkingRoot().setRootId(source.getWorkingRoot().getRootId());
        child.getWorkingRoot().setHostPath(source.getWorkingRoot().getHostPath());
        child.getWorkingRoot().setSource(WorkingRootService.SOURCE_CONTINUATION);
        child.getWorkingRoot().setResolvedAt(java.time.Instant.now());
    }

    /**
     * The binding fingerprint: the four columns admission already validated, hashed in a
     * fixed order.
     *
     * <p>{@code API_TYPE_REBIND_REQUIRED} compares a live binding against this value instead of
     * re-deriving the decision from (mutated) Session columns. The connection id and revision
     * are in
     * the hash because a revision bump is exactly the drift that code exists to catch; provider and
     * model are in it because they can be re-pointed on the same connection.</p>
     */
    public static String fingerprint(String provider, String model, String providerConnectionId,
                                     Long connectionRevision) {
        String canonical = String.join("\u0000",
                nullToEmpty(providerConnectionId),
                connectionRevision == null ? "" : connectionRevision.toString(),
                nullToEmpty(provider), nullToEmpty(model));
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return FINGERPRINT_PREFIX
                    + HexFormat.of()
                            .formatHex(sha.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    /**
     * The permission path at admission: the leaf's own grants are deliberately NOT copied (they are
     * the decision side's job and would double the document), only the binding atoms each hop
     * holds,
     * which are the ceilings a later revoke must not lift for an in-flight Run.
     *
     * <p>An unresolvable path is recorded as
     * {@code {"status":"unavailable","reason":...}} rather than
     * thrown: the Run itself has already passed admission, and a freeze failure must not become a
     * "cannot start a run" outage. The marker keeps the failure visible instead of silently storing
     * an empty document that reads like "no permissions".</p>
     */
    private JsonNode permissionPath(ChatRun run, Session session, boolean unbound,
                                    SessionParticipantService.Responder responder) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("capturedAt", java.time.Instant.now().toString());
        root.put("sessionId", session.getId() == null ? "" : session.getId().toString());
        root.put("modelBinding", unbound ? "unbound" : "bound");
        freezeFileRoots(root, run, session, runPrincipal(responder));
        freezeMembers(root, session);
        try {
            GrantPrincipalPathResolver.AgentPath path = principalPaths.resolveAgent(
                    session.getUserId(), session.getWorkspaceId(), session.getId().toString());
            root.put("leafPrincipalId", path.principalId().toString());
            var hops = objectMapper.createArrayNode();
            for (SessionReadService.SessionPathView hop : path.sessionPath()) {
                ObjectNode hopNode = objectMapper.createObjectNode();
                hopNode.put("sessionId", hop.id().toString());
                hopNode.put("kind", hop.kind() == null ? "" : hop.kind());
                String principalId = hop.agentPrincipalId();
                hopNode.put("agentPrincipalId", principalId == null ? "" : principalId);
                WorkspaceAgent binding = principalId == null || principalId.isBlank() ? null
                        : workspaceAgents.findById(
                                new WorkspaceAgentId(UUID.fromString(principalId),
                                UUID.fromString(session.getWorkspaceId()))).orElse(null);
                if (binding == null) {
                    hopNode.put("binding", "missing");
                } else {
                    hopNode.set("atoms", binding.getPermissionsSnapshot());
                }
                hops.add(hopNode);
            }
            root.set("hops", hops);
            root.put("status", "frozen");
        } catch (RuntimeException unavailable) {
            logger.warn("[LIFECYCLE] service=cp event=run_permission_freeze_unavailable"
                    + " sessionId={} reason={}",
                    session.getId(), unavailable.getMessage());
            root.put("status", "unavailable");
            root.put("reason", unavailable.getClass().getSimpleName());
        }
        return root;
    }

    /**
     * D-1982: the root + access result is part of the same admission snapshot. It is written
     * beside the permission path (not nested under it) so the two failure markers stay independent:
     * a broken principal path must not erase the roots the Run was admitted with, and vice versa.
     */
    private void freezeFileRoots(ObjectNode root, ChatRun run, Session session,
                                 RunPrincipal principal) {
        try {
            WorkspacePermissionRootsService.FrozenRoots frozen =
                    permissionRoots.freeze(session.getWorkspaceId(), session.getIsolationMode(),
                            principal == null ? null
                                    : new WorkspacePermissionRootsService.Subject(
                                            run.getUserId(), session.getId().toString(),
                                            principal.kind(), principal.principalId()));
            root.setAll(permissionRoots.snapshot(frozen));
        } catch (RuntimeException unavailable) {
            ObjectNode marker = objectMapper.createObjectNode();
            marker.put("isolation", session.getIsolationMode() == null
                    ? Session.ISOLATION_WORKSPACE : session.getIsolationMode());
            marker.put("executionMode", "unknown");
            marker.put("rootsStatus", "unavailable");
            marker.put("reason", unavailable.getClass().getSimpleName());
            root.setAll(marker);
            logger.warn("[LIFECYCLE] service=cp event=run_roots_freeze_unavailable"
                            + " sessionId={} workspaceId={} reason={}",
                    session.getId(), session.getWorkspaceId(), unavailable.getMessage());
        }
    }

    /**
     * Resolve the Run's working root once and write it beside the frozen permission roots. The
     * membership check consumes the just-written snapshot, so the two facts cannot disagree.
     */
    private void freezeWorkingRoot(ChatRun run, Session session) {
        if (workingRoots == null) {
            return;
        }
        // task-2088: a Run resolves and freezes a working root at admission. A workspace-less
        // Session has no root namespace, so this must fail closed with WORKING_ROOT_REQUIRED
        // rather than persisting a Run whose working-root projection is silently empty.
        WorkingRootService.Resolved resolved = workingRoots.resolveForRun(session);
        workingRoots.requireInPermissionSnapshot(resolved, run.getPermissionSnapshot());
        run.getWorkingRoot().setRootId(resolved.rootId());
        run.getWorkingRoot().setHostPath(resolved.hostPath());
        run.getWorkingRoot().setSource(resolved.source());
        run.getWorkingRoot().setResolvedAt(resolved.resolvedAt());
        if (run.getPermissionSnapshot() instanceof ObjectNode root) {
            ObjectNode working = root.putObject("workingRoot");
            working.put("rootId", resolved.rootId().toString());
            working.put("source", resolved.source());
            working.put("resolvedAt", resolved.resolvedAt().toString());
        }
    }

    /**
     * The subject this Run actually answers as. The caller passed the responder identity already,
     * so this is a bounded read of the same roster — never a second identity resolution.
     */
    private RunPrincipal runPrincipal(SessionParticipantService.Responder responder) {
        return responder == null || responder.principalId() == null ? null
                : new RunPrincipal(responder.principalKind(), responder.principalId());
    }

    private record RunPrincipal(String kind, UUID principalId) {}

    /**
     * Freeze every member's explicit sessionPermission. A missing member section would make an
     * in-flight Run look as if no narrowing had ever been configured, so this capture is outside
     * the grant-path try/catch: a broken ancestor path must not erase the member snapshot.
     */
    private void freezeMembers(ObjectNode root, Session session) {
        var members = objectMapper.createArrayNode();
        for (SessionParticipant member : sessionParticipants
                .findBySessionIdOrderByOrderIndexAsc(session.getId())) {
            ObjectNode memberNode = objectMapper.createObjectNode();
            memberNode.put("participantId", member.getId().toString());
            memberNode.put("principalKind", member.getPrincipalKind());
            memberNode.put("principalId", member.getPrincipalId().toString());
            String[] permission = member.getSessionPermission();
            if (permission == null) {
                memberNode.putNull("sessionPermission");
                memberNode.put("permissionSource", "base");
            } else {
                var atoms = objectMapper.createArrayNode();
                for (String encoded : permission) {
                    try {
                        atoms.add(objectMapper.readTree(encoded));
                    } catch (RuntimeException invalidAtom) {
                        ObjectNode marker = objectMapper.createObjectNode();
                        marker.put("status", "unreadable");
                        marker.put("reason", invalidAtom.getClass().getSimpleName());
                        atoms.add(marker);
                    }
                }
                memberNode.set("sessionPermission", atoms);
                memberNode.put("permissionSource", "session");
            }
            members.add(memberNode);
        }
        root.set("members", members);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
