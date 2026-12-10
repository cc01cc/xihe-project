package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import tools.jackson.databind.JsonNode;
import java.util.UUID;

/**
 * WorkspaceMaterializationSupport — split out of {@link WorkspaceService} (task-1266 第 1 波 1b).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
class WorkspaceMaterializationSupport {
    private final WorkspaceService s;

    WorkspaceMaterializationSupport(WorkspaceService s) {
        this.s = s;
    }

    public int materializeDefaultAgents(UUID workspaceId, String ownerId) {
        AgentPrincipalService principalService = s.agentPrincipals.getIfAvailable();
        if (principalService == null) {
            WorkspaceService.logger.warn("[LIFECYCLE] service=cp event=workspace_default_agents_skipped workspaceId={}"
                    + " reason=NO_AGENT_PRINCIPAL_SERVICE", workspaceId);
            return 0;
        }
        String raw;
        try {
            raw = s.configService.resolve(WorkspacelessDefaultRoster.DOMAIN,
                    WorkspacelessDefaultRoster.KEY, UUID.fromString(ownerId), null);
        } catch (RuntimeException unreadable) {
            WorkspaceService.logger.warn("[LIFECYCLE] service=cp event=workspace_default_agents_skipped workspaceId={}"
                            + " reason=CONFIG_UNREADABLE failureType={}",
                    workspaceId, unreadable.getClass().getSimpleName());
            return 0;
        }
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        JsonNode parsed;
        try {
            parsed = s.objectMapper.readTree(raw);
        } catch (tools.jackson.core.JacksonException invalidJson) {
            WorkspaceService.logger.warn("[LIFECYCLE] service=cp event=workspace_default_agents_skipped workspaceId={}"
                    + " reason=INVALID_JSON", workspaceId);
            return 0;
        }
        if (!parsed.isArray()) {
            WorkspaceService.logger.warn("[LIFECYCLE] service=cp event=workspace_default_agents_skipped workspaceId={}"
                    + " reason=NOT_AN_ARRAY", workspaceId);
            return 0;
        }
        int created = 0;
        for (JsonNode entry : parsed) {
            String principalIdText = entry.path("principalId").asText("");
            if (!com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.KIND_AGENT
                    .equals(entry.path("principalKind").asText(""))) {
                continue;
            }
            UUID principalId;
            try {
                principalId = UUID.fromString(principalIdText);
            } catch (IllegalArgumentException malformed) {
                WorkspaceService.logger.warn("[LIFECYCLE] service=cp event=workspace_default_agent_skipped workspaceId={}"
                        + " principalId={} reason=MALFORMED_ID", workspaceId, principalIdText);
                continue;
            }
            if (s.workspaceAgents.findById(new com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId(
                    principalIdText, workspaceId.toString())).isPresent()) {
                // Local row wins, always: the operator may have narrowed its cap or an earlier pass
                // already wrote it. Re-deriving the baseline here would silently undo that edit.
                continue;
            }
            try {
                Boolean written = s.defaultBindingTransaction.execute(status -> {
                    // "exists and not disabled" — the same second validation the resolution chain
                    // applies, now moved to the WRITE side (D-1922 revision of D-1438).
                    if (!principalService.isSessionAgentUsable(null, principalId)) {
                        WorkspaceService.logger.warn("[LIFECYCLE] service=cp event=workspace_default_agent_skipped"
                                + " workspaceId={} principalId={} reason=PRINCIPAL_MISSING_OR_DISABLED",
                                workspaceId, principalId);
                        return false;
                    }
                    // task-1015: default materialization is a SYSTEM write, not a human bind.
                    // It still validates existence/visibility, but never reuses the owner-only
                    // binding rule (which silently dropped every default for non-owner creators).
                    com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent materialized =
                            principalService.materializeDefaultWorkspaceAgent(ownerId, workspaceId, principalId);
                    if (materialized == null) {
                        WorkspaceService.logger.warn("[LIFECYCLE] service=cp event=workspace_default_agent_skipped"
                                + " workspaceId={} principalId={} reason=CREATOR_CANNOT_SEE_PRINCIPAL",
                                workspaceId, principalId);
                        return false;
                    }
                    return true;
                });
                if (Boolean.TRUE.equals(written)) {
                    created++;
                }
            } catch (RuntimeException refused) {
                WorkspaceService.logger.warn("[LIFECYCLE] service=cp event=workspace_default_agent_skipped workspaceId={}"
                                + " principalId={} reason={} detail={}",
                        workspaceId, principalId, refused.getClass().getSimpleName(), refused.getMessage());
            }
        }
        if (created > 0) {
            WorkspaceService.logger.info("[LIFECYCLE] service=cp event=workspace_default_agents_materialized workspaceId={}"
                    + " rows={}", workspaceId, created);
        }
        return created;
    }

    void scheduleDefaultAgentMaterialization(UUID workspaceId, String ownerId) {
        s.roots.scheduleAfterCommit(() -> {
            // The after-commit phase runs after the creator's request scope has been unwound
            // (FirstRunContentSeeder clears TenantContext before the outer transaction commits),
            // but AgentPrincipalService's gates and the durable-audit row assume "the acting user is
            // the current user". Bind it for this callback only and restore whatever was there.
            String previousUser = TenantContext.getUserId();
            TenantContext.setUserId(ownerId);
            try {
                materializeDefaultAgents(workspaceId, ownerId);
            } catch (RuntimeException failure) {
                WorkspaceService.logger.warn("[LIFECYCLE] service=cp event=workspace_default_agents_materialization_failed"
                                + " workspaceId={} failureType={} detail={}",
                        workspaceId, failure.getClass().getSimpleName(), failure.getMessage());
            } finally {
                // Restore only the identity slot: clear() would also drop a caller's workspace/capability
                // context when this pass runs inline (no active transaction).
                TenantContext.setUserId(previousUser);
            }
        });
    }
}
