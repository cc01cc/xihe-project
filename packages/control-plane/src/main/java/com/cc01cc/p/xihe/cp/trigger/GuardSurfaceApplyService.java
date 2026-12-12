package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class GuardSurfaceApplyService {
    private static final int DEFAULT_LIMIT = 50;
    private final GuardSurfaceApplyStore store;
    private final TriggerSubscriptionAuthorityPort authority;
    private final AuditLogger audit;
    public GuardSurfaceApplyService(GuardSurfaceApplyStore store,
                                    TriggerSubscriptionAuthorityPort authority,
                                    AuditLogger audit) {
        this.store = store;
        this.authority = authority;
        this.audit = audit;
    }
    @Transactional(readOnly = true)
    public List<GuardSurfaceApplyRecord> appliedForRun(UUID workspaceId, UUID runId,
                                                      UUID callerId, int limit) {
        authority.requireWorkspace(workspaceId, callerId);
        return store.appliedForRun(runId, bounded(limit)).stream()
                .filter(row -> workspaceId.equals(row.workspaceId()))
                .toList();
    }
    @Transactional(readOnly = true)
    public List<GuardSurfaceApplyRecord> appliedForWorkspace(UUID workspaceId, UUID callerId,
                                                            int limit) {
        authority.requireWorkspace(workspaceId, callerId);
        return store.appliedForWorkspace(workspaceId, bounded(limit));
    }
    @Transactional
    public Reverted revert(UUID workspaceId, UUID id, UUID callerId, String reason) {
        authority.requireWorkspace(workspaceId, callerId);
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
    public record Reverted(GuardSurfaceApplyRecord record, UUID auditId) {
    }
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
