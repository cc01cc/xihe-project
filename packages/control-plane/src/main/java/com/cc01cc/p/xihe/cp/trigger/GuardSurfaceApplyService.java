package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * task-1912: the read and revert face of an applied guard-surface narrowing.
 *
 * <p>The write side lives in {@code AssembledSurfaceAdviceExecutor}: one row per applied delivery,
 * carrying the before/after documents. This class is the product's answer to "show me what the
 * guard changed" and "put it back". Revert is a one-way, audited mark; the row is never deleted,
 * so who applied what and whether it was reverted stays answerable.</p>
 *
 * <p><b>Why revert does not re-apply the before document.</b> The narrowed surface only exists as
 * a fact that was observed at assembly time; the run that produced it has already dispatched.
 * Re-publishing the before document would change a <em>future</em> run's assembly, not undo the
 * past, and would create a second writer over the same surface. The durable mark is therefore
 * the authoritative answer: consumers that read {@link #appliedForRun} see the narrowing only
 * while the row is {@code applied}, and a reverted row is skipped.</p>
 */
@Service
public class GuardSurfaceApplyService {

    private static final int DEFAULT_LIMIT = 50;

    private final GuardSurfaceApplyStore store;
    private final WorkspaceService workspaces;
    private final AuditLogger audit;

    public GuardSurfaceApplyService(GuardSurfaceApplyStore store, WorkspaceService workspaces,
                                    AuditLogger audit) {
        this.store = store;
        this.workspaces = workspaces;
        this.audit = audit;
    }

    /** The still-effective applies of one run, after checking the caller can read the workspace. */
    @Transactional(readOnly = true)
    public List<GuardSurfaceApplyRecord> appliedForRun(UUID workspaceId, UUID runId,
                                                      UUID callerId, int limit) {
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), callerId.toString());
        return store.appliedForRun(runId, bounded(limit)).stream()
                .filter(row -> workspaceId.equals(row.workspaceId()))
                .toList();
    }

    /** The still-effective applies of one workspace, after checking workspace access. */
    @Transactional(readOnly = true)
    public List<GuardSurfaceApplyRecord> appliedForWorkspace(UUID workspaceId, UUID callerId,
                                                            int limit) {
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), callerId.toString());
        return store.appliedForWorkspace(workspaceId, bounded(limit));
    }

    /**
     * Marks one apply reverted. Returns {@code true} only when this call flipped the row; a second
     * revert of the same apply is a 409 {@code GUARD_SURFACE_ALREADY_REVERTED}, not a silent no-op,
     * so a retried UI action cannot look like a fresh revert.
     */
    @Transactional
    public Reverted revert(UUID workspaceId, UUID id, UUID callerId, String reason) {
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), callerId.toString());
        GuardSurfaceApplyRecord row = store.find(id)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "GUARD_SURFACE_APPLICATION_NOT_FOUND",
                        "Guard-surface application not found"));
        if (!workspaceId.equals(row.workspaceId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND,
                    "GUARD_SURFACE_APPLICATION_NOT_FOUND",
                    "Guard-surface application not found");
        }
        if (!GuardSurfaceApplyRecord.STATUS_APPLIED.equals(row.status())) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "GUARD_SURFACE_ALREADY_REVERTED",
                    "Guard-surface application is already reverted");
        }
        boolean flipped = store.revert(id, reason);
        if (!flipped) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "GUARD_SURFACE_ALREADY_REVERTED",
                    "Guard-surface application is already reverted");
        }
        UUID auditId = audit.recordDurableChange(callerId.toString(), workspaceId.toString(),
                "guard_surface_application_reverted", "guard_surface_application",
                id.toString(),
                Map.of("surface", row.surface(),
                        "advisorKind", row.advisorKind(),
                        "runId", row.runId().toString(),
                        "reason", reason == null ? "" : reason).toString());
        GuardSurfaceApplyRecord reverted = store.find(id).orElseThrow();
        return new Reverted(reverted, auditId);
    }

    /** The reverted row plus the durable audit id, so the response can name both facts. */
    public record Reverted(GuardSurfaceApplyRecord record, UUID auditId) {
    }

    /**
     * The wire projection of one applied narrowing.
     *
     * <p>The card requires advice to carry {@code reason + refs}, never the surface body. The
     * before/after documents are kept in the durable row for audit and revert, but a governance
     * read must not hand a {@code taskSummary} (user content) to every reader. This view therefore
     * exposes the field <em>names</em> only: enough to see what changed and to open the audit row,
     * without the values.</p>
     */
    public record ApplicationView(
            UUID id,
            UUID workspaceId,
            UUID runId,
            UUID sessionId,
            String advisorKind,
            String surface,
            String eventType,
            List<String> grantRefs,
            String status,
            String reason,
            java.time.Instant appliedAt,
            java.time.Instant revertedAt,
            List<String> beforeFields,
            List<String> afterFields) {

        public static ApplicationView of(GuardSurfaceApplyRecord row) {
            return new ApplicationView(row.id(), row.workspaceId(), row.runId(), row.sessionId(),
                    row.advisorKind(), row.surface(), row.eventType(), row.grantRefs(),
                    row.status(), row.reason(), row.appliedAt(), row.revertedAt(),
                    fields(row.beforeDoc()), fields(row.afterDoc()));
        }

        private static List<String> fields(tools.jackson.databind.node.ObjectNode document) {
            if (document == null) {
                return List.of();
            }
            List<String> names = new java.util.ArrayList<>();
            document.propertyNames().forEach(names::add);
            java.util.Collections.sort(names);
            return List.copyOf(names);
        }
    }

    private static int bounded(int limit) {
        return limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, 200);
    }
}
