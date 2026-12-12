package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.policy.LayeredPolicyResolver;
import com.cc01cc.p.xihe.cp.policy.SessionApprovalMode;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Read projections and grant-context lookups for approvals (no state transitions). */
final class ApprovalQueryService {
    private static final List<String> ACTIONABLE_SUMMARY_STATES = List.of("pending", "dispatch_unknown");
    private static final List<String> AGENT_WAITING_MOUTH_STATES =
            List.of("pending", "dispatching", "dispatch_unknown", "approved", "rejected", "expired");
    private final ChatApprovalRepository approvalRepository;
    private final ApprovalPolicySummary policySummary;
    private final UserRepository userRepository;
    private final SessionApprovalMode sessionApprovalMode;
    private final WorkspaceRepository workspaceRepository;

    ApprovalQueryService(ChatApprovalRepository approvalRepository, ApprovalPolicySummary policySummary,
                         UserRepository userRepository, SessionApprovalMode sessionApprovalMode,
                         WorkspaceRepository workspaceRepository) {
        this.approvalRepository = approvalRepository;
        this.policySummary = policySummary;
        this.userRepository = userRepository;
        this.sessionApprovalMode = sessionApprovalMode;
        this.workspaceRepository = workspaceRepository;
    }

    List<ApprovalService.DecidedApprovalView> listDecidedForConstraints(String sessionId) {
        return approvalRepository
                .findBySessionIdAndStateInOrderByCreatedAtDesc(
                        sessionId, List.of("approved", "rejected", "expired"))
                .stream()
                .map(row -> new ApprovalService.DecidedApprovalView(
                        row.getTool(), row.getAction(), row.getState(), row.getApproved()))
                .toList();
    }

    List<Map<String, Object>> replayPending(String sessionId, String userId, String workspaceId) {
        return approvalRepository
                .findBySessionIdAndUserIdAndWorkspaceIdAndStateInOrderByCreatedAtAsc(
                        sessionId, userId, workspaceId, ApprovalService.REPLAYABLE_STATES)
                .stream()
                .filter(approval -> approval.getExpiresAt().isAfter(Instant.now()))
                .map(approval -> payloadFor(approval, true))
                .toList();
    }

    List<Map<String, Object>> findActiveForRun(String runId, String userId, String workspaceId) {
        return approvalRepository
                .findByRunIdAndStateIn(runId, ApprovalService.REPLAYABLE_STATES)
                .stream()
                .filter(approval -> approval.getUserId().equals(userId)
                        && approval.getWorkspaceId().equals(workspaceId)
                        && approval.getExpiresAt().isAfter(Instant.now()))
                .map(approval -> payloadFor(approval, true))
                .toList();
    }

    List<Map<String, Object>> pendingSummaries(String userId, String workspaceId) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Instant> oldest = new LinkedHashMap<>();
        Instant now = Instant.now();
        for (ChatApproval row
                : approvalRepository.findByUserIdAndWorkspaceIdAndStateInAndExpiresAtAfterOrderByCreatedAtAsc(
                        userId, workspaceId, ACTIONABLE_SUMMARY_STATES, now)) {
            if (row.getExpiresAt().isBefore(now)) {
                continue;
            }
            counts.merge(row.getSessionId(), 1, Integer::sum);
            oldest.merge(row.getSessionId(), row.getCreatedAt(),
                    (left, right) -> left.isBefore(right) ? left : right);
        }
        List<Map<String, Object>> summaries = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("sessionId", entry.getKey());
            summary.put("workspaceId", workspaceId);
            summary.put("count", entry.getValue());
            summary.put("oldestRequestedAt", oldest.get(entry.getKey()));
            summaries.add(summary);
        }
        return summaries;
    }

    Optional<ApprovalService.AgentApprovalWaitingView> agentWaitingRow(String runId) {
        UUID id;
        try {
            id = UUID.fromString(runId);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
        Optional<ChatApproval> found = approvalRepository
                .findFirstByRunIdAndStateInOrderByCreatedAtDescRequestIdDesc(
                        id.toString(), AGENT_WAITING_MOUTH_STATES);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        ChatApproval row = found.get();
        Instant now = Instant.now();
        if ("pending".equals(row.getState()) && !row.getExpiresAt().isAfter(now)) {
            int settled = approvalRepository.settleExpiredPendingById(row.getRequestId(), now);
            if (settled != 1) {
                Optional<ChatApproval> fresh = approvalRepository
                        .findFirstByRunIdAndStateInOrderByCreatedAtDescRequestIdDesc(
                                id.toString(), AGENT_WAITING_MOUTH_STATES);
                if (fresh.isEmpty()) {
                    return Optional.empty();
                }
                row = fresh.get();
            } else {
                return Optional.of(new ApprovalService.AgentApprovalWaitingView(
                        row.getRequestId().toString(), "expired", row.getExpiresAt()));
            }
        }
        String wireState = switch (row.getState()) {
            case "pending", "dispatching", "dispatch_unknown" -> "pending";
            default -> row.getState();
        };
        Instant expiresAt = "pending".equals(wireState) || "expired".equals(wireState)
                ? row.getExpiresAt() : null;
        return Optional.of(new ApprovalService.AgentApprovalWaitingView(
                row.getRequestId().toString(), wireState, expiresAt));
    }

    Map<String, Object> livePayload(ChatApproval approval) {
        return payloadFor(approval, false);
    }

    Optional<Map<String, Object>> displayPolicy(ChatApproval approval) {
        return policySummary.readStored(approval.getPolicySummary());
    }

    Map<String, Object> payloadFor(ChatApproval approval, boolean replayed) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", approval.getRequestId().toString());
        payload.put("runId", approval.getRunId());
        payload.put("sessionId", approval.getSessionId());
        payload.put("workspaceId", approval.getWorkspaceId());
        Map<String, Object> applicant = new LinkedHashMap<>();
        applicant.put("principalId", approval.getUserId());
        applicant.put("displayName", applicantDisplayName(approval.getUserId()));
        payload.put("applicant", applicant);
        payload.put("tool", approval.getTool());
        payload.put("action", approval.getAction());
        payload.put("details", approval.getDetails());
        payload.put("argumentsHash", approval.getArgumentsHash());
        payload.put("expiresAt", approval.getExpiresAt());
        payload.put("state", approval.getState());
        payload.put("origin", approval.getOrigin());
        payload.put("replayed", replayed);
        policySummary.readStored(approval.getPolicySummary()).ifPresent(policy -> {
            if (approval.getModeAtGrant() != null && !approval.getModeAtGrant().isBlank()) {
                Map<String, Object> enriched = new LinkedHashMap<>(policy);
                enriched.put("modeAtGrant", approval.getModeAtGrant());
                payload.put("policy", enriched);
            } else {
                payload.put("policy", policy);
            }
        });
        if (!payload.containsKey("policy")
                && approval.getModeAtGrant() != null && !approval.getModeAtGrant().isBlank()) {
            payload.put("modeAtGrant", approval.getModeAtGrant());
        }
        return payload;
    }

    String effectiveModeAtGrant(ChatApproval approval) {
        String storedMode = approval.getModeAtGrant();
        if (storedMode != null && !storedMode.isBlank()) {
            return storedMode;
        }
        return sessionMode(approval.getSessionId());
    }

    String sessionMode(String sessionId) {
        return sessionApprovalMode.modeOf(sessionId)
                .filter(mode -> mode != null && !mode.isBlank())
                .orElse(LayeredPolicyResolver.MODE_MANUAL);
    }

    Integer sandboxGeneration(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return null;
        }
        try {
            return workspaceRepository.findById(UUID.fromString(workspaceId))
                    .map(Workspace::getGeneration)
                    .map(generation -> generation == null ? 0 : generation)
                    .orElse(null);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String applicantDisplayName(String userId) {
        if (userRepository == null || userId == null || userId.isBlank()) {
            return null;
        }
        try {
            return userRepository.findById(UUID.fromString(userId))
                    .map(user -> {
                        String username = user.getUsername();
                        return username == null || username.isBlank() ? null : username;
                    })
                    .orElse(null);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
