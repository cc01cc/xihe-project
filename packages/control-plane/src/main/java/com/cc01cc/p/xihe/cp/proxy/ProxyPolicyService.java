package com.cc01cc.p.xihe.cp.proxy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * D-2004 §2/§4: the three-layer selection service.
 *
 * <p>The instance owns the registry, the default and the hard boundary. A workspace may only pick
 * inside that boundary (or inherit), a session may only store the final value, and an admitted Run
 * freezes what resolution produced. Every widening attempt is rejected with its own problem code;
 * nothing is clamped silently.</p>
 *
 * <p>The service never resolves outbound transport. It records the choice; the egress slices
 * (Provider connection, Remote MCP, managed Node download) own CONNECT/SOCKS5 and the credential
 * lease. That split is what keeps one registry from turning into four copies of proxy logic.</p>
 */
@Service
public class ProxyPolicyService {

    /** Instance policy row view. `approvedProxyKeys` is the boundary; no secret is present. */
    public record InstancePolicyView(String exitKind, String defaultSelection,
                                     List<String> approvedProxyKeys, boolean allowDirect,
                                     long revision) {}

    public record WorkspacePolicyView(String workspaceId, String exitKind, String selection,
                                      long revision) {}

    public record SessionSelectionView(String sessionId, String exitKind, String selection,
                                       long revision) {}

    public record ResolvedView(String exitKind, String selection, String source,
                               boolean direct) {}

    public record InstancePolicyWrite(String defaultSelection, List<String> approvedProxyKeys,
                                      Boolean allowDirect) {}

    private final ProxyRegistryRepository registry;
    private final ProxyInstancePolicyRepository instancePolicies;
    private final ProxyWorkspacePolicyRepository workspacePolicies;
    private final ProxySessionSelectionRepository sessionSelections;
    private final ProxyRunFreezeRepository runFreezes;
    private final AuditLogger audit;

    public ProxyPolicyService(ProxyRegistryRepository registry,
                              ProxyInstancePolicyRepository instancePolicies,
                              ProxyWorkspacePolicyRepository workspacePolicies,
                              ProxySessionSelectionRepository sessionSelections,
                              ProxyRunFreezeRepository runFreezes,
                              AuditLogger audit) {
        this.registry = registry;
        this.instancePolicies = instancePolicies;
        this.workspacePolicies = workspacePolicies;
        this.sessionSelections = sessionSelections;
        this.runFreezes = runFreezes;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ instance

    @Transactional(readOnly = true)
    public InstancePolicyView instancePolicy(ProxyExitKind exitKind) {
        return viewOf(requireInstanceRow(exitKind));
    }

    @Transactional(readOnly = true)
    public List<InstancePolicyView> instancePolicies() {
        return instancePolicies.findAll().stream().map(ProxyPolicyService::viewOf).toList();
    }

    /**
     * Replaces the instance default and hard boundary. The default must be inside the boundary;
     * every approved key must exist, belong to this exit kind and be enabled. A boundary that
     * disallows direct while approving nothing is refused (that is an unusable policy, not a
     * stricter one).
     */
    @Transactional
    public InstancePolicyView writeInstancePolicy(String actorId, ProxyExitKind exitKind,
                                                  InstancePolicyWrite write) {
        if (write == null) {
            throw ProxyProblem.invalid("instance proxy policy is required");
        }
        ProxyInstancePolicy row = requireInstanceRow(exitKind);
        ProxySelection defaultSelection = ProxySelection.parse(write.defaultSelection());
        boolean allowDirect = write.allowDirect() == null ? row.isAllowDirect() : write.allowDirect();
        Set<String> approved = new LinkedHashSet<>();
        if (write.approvedProxyKeys() != null) {
            for (String rawKey : write.approvedProxyKeys()) {
                String key = ProxyRegistryService.validateKey(rawKey);
                requireApprovedKey(key, exitKind);
                approved.add(key);
            }
        } else {
            approved.addAll(row.getApprovedProxyKeys());
        }
        if (!allowDirect && approved.isEmpty()) {
            throw ProxyProblem.outsideInstanceBoundary(
                    "a boundary that disallows direct must approve at least one proxy");
        }
        if (defaultSelection.registry() && !approved.contains(defaultSelection.proxyKey())) {
            throw ProxyProblem.outsideInstanceBoundary(
                    "the default proxy is not in the approved set: " + defaultSelection.wireValue());
        }
        if ((defaultSelection.direct() || defaultSelection.system()) && !allowDirect) {
            throw ProxyProblem.directForbidden();
        }
        row.setDefaultSelection(defaultSelection.wireValue());
        row.setApprovedProxyKeys(new ArrayList<>(approved));
        row.setAllowDirect(allowDirect);
        row.setRevision(row.getRevision() + 1);
        instancePolicies.save(row);
        audit.recordInstanceDurableChange(actorId, "proxy_instance_policy_write",
                "proxy_instance_policy", exitKind.wireName(),
                "default=" + row.getDefaultSelection() + " approved=" + approved
                        + " allowDirect=" + allowDirect + " revision=" + row.getRevision());
        return viewOf(row);
    }

    // ----------------------------------------------------------------- workspace

    @Transactional(readOnly = true)
    public Optional<WorkspacePolicyView> workspacePolicy(UUID workspaceId, ProxyExitKind exitKind) {
        return workspacePolicies.findById(new ProxyWorkspacePolicy.ProxyWorkspacePolicyId(
                        workspaceId, exitKind.wireName()))
                .map(row -> new WorkspacePolicyView(workspaceId.toString(), row.getId().getExitKind(),
                        row.getSelection(), row.getRevision()));
    }

    /**
     * Workspace write. A null selection clears the row back to "inherit". A non-null selection must
     * be inside the instance boundary: an unknown key, a proxy of another exit kind, a disabled
     * entry, or {@code direct} while the instance disallowed it is rejected as widening.
     */
    @Transactional
    public WorkspacePolicyView writeWorkspacePolicy(String actorId, UUID workspaceId,
                                                    ProxyExitKind exitKind, String selection) {
        ProxyLayerPolicy boundary = instanceBoundary(exitKind);
        ProxyWorkspacePolicy row = workspacePolicies.findById(
                        new ProxyWorkspacePolicy.ProxyWorkspacePolicyId(workspaceId, exitKind.wireName()))
                .orElseGet(() -> {
                    ProxyWorkspacePolicy created = new ProxyWorkspacePolicy(workspaceId, exitKind);
                    created.setCreatedAt(Instant.now());
                    return created;
                });
        if (selection == null || selection.isBlank()) {
            row.setSelection(null);
        } else {
            ProxySelection parsed;
            try {
                parsed = ProxySelection.parse(selection);
            } catch (IllegalArgumentException invalid) {
                throw ProxyProblem.invalid(invalid.getMessage());
            }
            if (parsed.direct() || parsed.system()) {
                if (!boundary.directAllowed()) {
                    throw ProxyProblem.workspaceWidensBoundary(
                            "the instance boundary disallows direct");
                }
            } else {
                requireApprovedKey(parsed.proxyKey(), exitKind);
                if (!boundary.approvedKeys().contains(parsed.proxyKey())) {
                    throw ProxyProblem.workspaceWidensBoundary(
                            "workspace selected a proxy the instance has not approved: "
                                    + parsed.proxyKey());
                }
            }
            row.setSelection(parsed.wireValue());
        }
        row.setRevision(row.getRevision() + 1);
        workspacePolicies.save(row);
        audit.recordDurableChange(actorId, workspaceId.toString(), "proxy_workspace_policy_write",
                "proxy_workspace_policy", exitKind.wireName(),
                "selection=" + row.getSelection() + " revision=" + row.getRevision());
        return new WorkspacePolicyView(workspaceId.toString(), exitKind.wireName(),
                row.getSelection(), row.getRevision());
    }

    // ------------------------------------------------------------------- session

    @Transactional(readOnly = true)
    public Optional<SessionSelectionView> sessionSelection(UUID sessionId, ProxyExitKind exitKind) {
        return sessionSelections.findById(new ProxySessionSelection.ProxySessionSelectionId(
                        sessionId, exitKind.wireName()))
                .map(row -> new SessionSelectionView(sessionId.toString(),
                        row.getId().getExitKind(), row.getSelection(), row.getRevision()));
    }

    /**
     * Session write. The session stores the final value only; it cannot widen. When the instance
     * hard boundary forbids overrides, any session row is rejected with
     * {@link ProxyProblem#PROXY_SESSION_OVERRIDE_FORBIDDEN}. A null selection clears the row back
     * to "follow workspace/instance".
     */
    @Transactional
    public Optional<SessionSelectionView> writeSessionSelection(String actorId, UUID sessionId,
                                                                ProxyExitKind exitKind,
                                                                String selection,
                                                                boolean sessionMayOverride) {
        ProxyLayerPolicy boundary = instanceBoundary(exitKind);
        if (sessionMayOverride == false && selection != null && !selection.isBlank()) {
            throw ProxyProblem.sessionOverrideForbidden();
        }
        Optional<ProxySessionSelection> existing = sessionSelections.findById(
                new ProxySessionSelection.ProxySessionSelectionId(sessionId, exitKind.wireName()));
        if (selection == null || selection.isBlank()) {
            existing.ifPresent(sessionSelections::delete);
            if (existing.isPresent()) {
                audit.recordDurableChange(actorId, null, "proxy_session_selection_clear",
                        "proxy_session_selection", exitKind.wireName(), "session=" + sessionId);
            }
            return Optional.empty();
        }
        ProxySelection parsed;
        try {
            parsed = ProxySelection.parse(selection);
        } catch (IllegalArgumentException invalid) {
            throw ProxyProblem.invalid(invalid.getMessage());
        }
        verifyWithinBoundary(parsed, boundary, exitKind);
        ProxySessionSelection row = existing.orElseGet(() -> {
            ProxySessionSelection created =
                    new ProxySessionSelection(sessionId, exitKind, parsed.wireValue());
            created.setCreatedAt(Instant.now());
            return created;
        });
        row.setSelection(parsed.wireValue());
        row.setRevision(row.getRevision() + 1);
        sessionSelections.save(row);
        audit.recordDurableChange(actorId, null, "proxy_session_selection_write",
                "proxy_session_selection", exitKind.wireName(),
                "session=" + sessionId + " selection=" + row.getSelection());
        return Optional.of(new SessionSelectionView(sessionId.toString(), exitKind.wireName(),
                row.getSelection(), row.getRevision()));
    }

    // -------------------------------------------------------------------- resolve

    /**
     * Three-layer resolution for an existing session. Reads instance, workspace and session rows,
     * and returns the same resolution the freeze would store. The `sessionMayOverride` switch comes
     * from the instance policy's hard-boundary semantics: a later egress slice can set it false to
     * pin every session to the workspace/instance value.
     */
    @Transactional(readOnly = true)
    public ResolvedView resolve(UUID workspaceId, UUID sessionId, ProxyExitKind exitKind) {
        ProxyInstancePolicy instanceRow = requireInstanceRow(exitKind);
        ProxyLayerPolicy instance = new ProxyLayerPolicy(instanceRow.isAllowDirect(),
                new LinkedHashSet<>(instanceRow.getApprovedProxyKeys()),
                ProxySelection.parse(instanceRow.getDefaultSelection()));
        ProxyLayerPolicy workspace = workspaceId == null ? null
                : workspacePolicies.findById(new ProxyWorkspacePolicy.ProxyWorkspacePolicyId(
                        workspaceId, exitKind.wireName()))
                        .filter(row -> row.getSelection() != null)
                        .map(row -> ProxyLayerPolicy.narrowing(
                                instance, ProxySelection.parse(row.getSelection())))
                        .orElse(null);
        ProxyLayerPolicy session = sessionId == null ? null
                : sessionSelections.findById(new ProxySessionSelection.ProxySessionSelectionId(
                        sessionId, exitKind.wireName()))
                        .map(row -> ProxyLayerPolicy.narrowing(
                                instance, ProxySelection.parse(row.getSelection())))
                        .orElse(null);
        ProxyPolicyResolver.Resolution resolution = ProxyPolicyResolver.resolve(
                instance, workspace, session, true);
        return new ResolvedView(exitKind.wireName(), resolution.selection().wireValue(),
                sourceName(resolution.source()), resolution.direct());
    }

    /**
     * D-2019: validate a Provider connection's stored choice against the current instance
     * boundary. A null/blank value means inherit and is not resolved here.
     */
    @Transactional(readOnly = true)
    public ProxySelection validateProviderConnectionSelection(String rawSelection) {
        if (rawSelection == null || rawSelection.isBlank()) {
            return null;
        }
        ProxySelection selection;
        try {
            selection = ProxySelection.parse(rawSelection);
        } catch (IllegalArgumentException invalid) {
            throw ProxyProblem.invalid(invalid.getMessage());
        }
        // D-2034: system is the MVP default and needs no instance registry boundary.
        if (selection.system()) {
            return selection;
        }
        requireConnectionSelectionWithinBoundary(selection, ProxyExitKind.PROVIDER_CONNECTION);
        return selection;
    }

    // --------------------------------------------------------------------- freeze

    /** Freeze result: immutable after the first write. A repeat call is a conflict, not an update. */
    public record FreezeView(String runId, String exitKind, String selection,
                             long registryRevision, String frozenAt) {}

    @Transactional
    public FreezeView freezeRun(String actorId, UUID runId, UUID workspaceId, UUID sessionId,
                                ProxyExitKind exitKind) {
        return writeFreeze(actorId, runId, workspaceId, sessionId, exitKind, null);
    }

    /**
     * D-2019: freeze the Provider connection choice in the same admission transaction that
     * writes {@code chat_runs}. A connection-level selection wins after boundary validation;
     * a null connection choice resolves the existing three-layer policy.
     */
    @Transactional
    public FreezeView freezeProviderConnectionRun(
            String actorId, UUID runId, UUID workspaceId, UUID sessionId,
            ProxySelection connectionSelection) {
        return writeFreeze(actorId, runId, workspaceId, sessionId,
                ProxyExitKind.PROVIDER_CONNECTION, connectionSelection);
    }

    /**
     * D-2019: a continuation child continues the parent Run, so its proxy freeze is copied from
     * the parent rather than re-resolved against the current connection registry or defaults.
     * The parent row is authoritative; a missing parent row is a conflict, never a direct
     * fallback.
     */
    @Transactional
    public FreezeView inheritRunFreeze(String actorId, UUID runId, UUID sourceRunId,
                                       UUID workspaceId, ProxyExitKind exitKind) {
        if (runFreezes.existsById(new ProxyRunFreeze.ProxyRunFreezeId(runId, exitKind.wireName()))) {
            throw ProxyProblem.runFreezeImmutable(runId.toString(), exitKind.wireName());
        }
        ProxyRunFreeze source = runFreezes.findById(
                        new ProxyRunFreeze.ProxyRunFreezeId(sourceRunId, exitKind.wireName()))
                .orElseThrow(() -> ProxyProblem.runFreezeMissing(
                        sourceRunId.toString(), exitKind.wireName()));
        ProxyRunFreeze row = new ProxyRunFreeze(runId, exitKind, source.getSelection(),
                source.getRegistryRevision());
        runFreezes.save(row);
        audit.recordDurableChange(actorId, workspaceId == null ? null : workspaceId.toString(),
                "proxy_run_freeze_inherited", "proxy_run_freeze", exitKind.wireName(),
                "run=" + runId + " sourceRun=" + sourceRunId + " selection="
                        + source.getSelection() + " registryRevision="
                        + source.getRegistryRevision());
        return freezeView(row);
    }

    private FreezeView writeFreeze(String actorId, UUID runId, UUID workspaceId, UUID sessionId,
                                   ProxyExitKind exitKind, ProxySelection connectionSelection) {
        if (runFreezes.existsById(new ProxyRunFreeze.ProxyRunFreezeId(runId, exitKind.wireName()))) {
            throw ProxyProblem.runFreezeImmutable(runId.toString(), exitKind.wireName());
        }
        String selection;
        String source;
        if (connectionSelection == null) {
            ResolvedView resolved = resolve(workspaceId, sessionId, exitKind);
            selection = resolved.selection();
            source = resolved.source();
        } else {
            requireConnectionSelectionWithinBoundary(connectionSelection, exitKind);
            selection = connectionSelection.wireValue();
            source = "provider_connection";
        }
        ProxyRunFreeze row = new ProxyRunFreeze(runId, exitKind, selection,
                registryRevision(exitKind));
        runFreezes.save(row);
        audit.recordDurableChange(actorId, workspaceId == null ? null : workspaceId.toString(),
                "proxy_run_freeze",
                "proxy_run_freeze", exitKind.wireName(),
                "run=" + runId + " selection=" + selection + " source=" + source);
        return freezeView(row);
    }

    /** Frozen selection for an admitted Run; empty when the Run predates this foundation slice. */
    @Transactional(readOnly = true)
    public Optional<FreezeView> frozenRun(UUID runId, ProxyExitKind exitKind) {
        return runFreezes.findById(new ProxyRunFreeze.ProxyRunFreezeId(runId, exitKind.wireName()))
                .map(ProxyPolicyService::freezeView);
    }

    // --------------------------------------------------------------------- helpers

    private ProxyInstancePolicy requireInstanceRow(ProxyExitKind exitKind) {
        return instancePolicies.findById(exitKind.wireName())
                .orElseThrow(() -> ProxyProblem.outsideInstanceBoundary(
                        "the instance has no policy row for " + exitKind.wireName()));
    }

    private ProxyLayerPolicy instanceBoundary(ProxyExitKind exitKind) {
        ProxyInstancePolicy row = requireInstanceRow(exitKind);
        return new ProxyLayerPolicy(row.isAllowDirect(),
                new LinkedHashSet<>(row.getApprovedProxyKeys()),
                ProxySelection.parse(row.getDefaultSelection()));
    }

    private void verifyWithinBoundary(ProxySelection selection, ProxyLayerPolicy boundary,
                                      ProxyExitKind exitKind) {
        if (selection.direct() || selection.system()) {
            if (!boundary.directAllowed()) {
                throw ProxyProblem.sessionOutsideBoundary("the instance boundary disallows direct");
            }
            return;
        }
        if (!boundary.approvedKeys().contains(selection.proxyKey())) {
            throw ProxyProblem.sessionOutsideBoundary(
                    "session selected a proxy outside the instance boundary: " + selection.proxyKey());
        }
    }

    private void requireConnectionSelectionWithinBoundary(
            ProxySelection selection, ProxyExitKind exitKind) {
        ProxyLayerPolicy boundary = instanceBoundary(exitKind);
        if (selection.direct() || selection.system()) {
            if (!boundary.directAllowed()) {
                throw ProxyProblem.outsideInstanceBoundary(
                        "the provider connection boundary disallows direct");
            }
            return;
        }
        requireApprovedKey(selection.proxyKey(), exitKind);
        if (!boundary.approvedKeys().contains(selection.proxyKey())) {
            throw ProxyProblem.outsideInstanceBoundary(
                    "provider connection selected a proxy outside the instance boundary: "
                            + selection.proxyKey());
        }
    }

    private void requireApprovedKey(String proxyKey, ProxyExitKind exitKind) {
        ProxyRegistryEntry entry = registry.findByProxyKey(proxyKey)
                .orElseThrow(() -> ProxyProblem.outsideInstanceBoundary(
                        "unknown approved proxy: " + proxyKey));
        if (!entry.getExitKind().equals(exitKind.wireName())) {
            throw ProxyProblem.outsideInstanceBoundary(
                    "proxy " + proxyKey + " is registered for " + entry.getExitKind()
                            + ", not " + exitKind.wireName());
        }
        if (!entry.isEnabled()) {
            throw ProxyProblem.outsideInstanceBoundary("proxy is disabled: " + proxyKey);
        }
    }

    private long registryRevision(ProxyExitKind exitKind) {
        return registry.findByExitKindOrderByProxyKeyAsc(exitKind.wireName()).stream()
                .mapToLong(ProxyRegistryEntry::getRevision).max().orElse(0L);
    }

    private static String sourceName(ProxyPolicyResolver.Source source) {
        return source.name().toLowerCase(Locale.ROOT);
    }

    private static InstancePolicyView viewOf(ProxyInstancePolicy row) {
        return new InstancePolicyView(row.getExitKind(), row.getDefaultSelection(),
                row.getApprovedProxyKeys(), row.isAllowDirect(), row.getRevision());
    }

    private static FreezeView freezeView(ProxyRunFreeze row) {
        return new FreezeView(row.getId().getRunId().toString(), row.getId().getExitKind(),
                row.getSelection(), row.getRegistryRevision(),
                row.getFrozenAt() == null ? null : row.getFrozenAt().toString());
    }
}
