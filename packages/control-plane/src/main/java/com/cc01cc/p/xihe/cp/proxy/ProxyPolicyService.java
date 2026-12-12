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

@Service
public class ProxyPolicyService {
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
    @Transactional(readOnly = true)
    public InstancePolicyView instancePolicy(ProxyExitKind exitKind) {
        return viewOf(requireInstanceRow(exitKind));
    }
    @Transactional(readOnly = true)
    public List<InstancePolicyView> instancePolicies() {
        return instancePolicies.findAll().stream().map(ProxyPolicyService::viewOf).toList();
    }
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
    @Transactional(readOnly = true)
    public Optional<WorkspacePolicyView> workspacePolicy(UUID workspaceId, ProxyExitKind exitKind) {
        return workspacePolicies.findById(new ProxyWorkspacePolicy.ProxyWorkspacePolicyId(
                        workspaceId, exitKind.wireName()))
                .map(row -> new WorkspacePolicyView(workspaceId.toString(), row.getId().getExitKind(),
                        row.getSelection(), row.getRevision()));
    }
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
    @Transactional(readOnly = true)
    public Optional<SessionSelectionView> sessionSelection(UUID sessionId, ProxyExitKind exitKind) {
        return sessionSelections.findById(new ProxySessionSelection.ProxySessionSelectionId(
                        sessionId, exitKind.wireName()))
                .map(row -> new SessionSelectionView(sessionId.toString(),
                        row.getId().getExitKind(), row.getSelection(), row.getRevision()));
    }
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
        if (selection.system()) {
            return selection;
        }
        requireConnectionSelectionWithinBoundary(selection, ProxyExitKind.PROVIDER_CONNECTION);
        return selection;
    }
    public record FreezeView(String runId, String exitKind, String selection,
                             long registryRevision, String frozenAt) {}
    @Transactional
    public FreezeView freezeRun(String actorId, UUID runId, UUID workspaceId, UUID sessionId,
                                ProxyExitKind exitKind) {
        return writeFreeze(actorId, runId, workspaceId, sessionId, exitKind, null);
    }
    @Transactional
    public FreezeView freezeProviderConnectionRun(
            String actorId, UUID runId, UUID workspaceId, UUID sessionId,
            ProxySelection connectionSelection) {
        return writeFreeze(actorId, runId, workspaceId, sessionId,
                ProxyExitKind.PROVIDER_CONNECTION, connectionSelection);
    }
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
    @Transactional(readOnly = true)
    public Optional<FreezeView> frozenRun(UUID runId, ProxyExitKind exitKind) {
        return runFreezes.findById(new ProxyRunFreeze.ProxyRunFreezeId(runId, exitKind.wireName()))
                .map(ProxyPolicyService::freezeView);
    }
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
