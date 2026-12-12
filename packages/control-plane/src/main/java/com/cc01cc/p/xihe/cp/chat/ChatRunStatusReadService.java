package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.util.RunLeaseStatusPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class ChatRunStatusReadService implements RunLeaseStatusPort {
    private final ChatRunRepository chatRuns;
    public ChatRunStatusReadService(ChatRunRepository chatRuns) {
        this.chatRuns = chatRuns;
    }
    public record ChatRunStatusView(
            UUID id,
            String status,
            String sessionId,
            String userId,
            String workspaceId,
            Instant createdAt,
            Instant updatedAt) {}
    @Transactional(readOnly = true)
    public Optional<ChatRunStatusView> findById(UUID id) {
        return chatRuns.findById(id).map(ChatRunStatusReadService::toView);
    }
    @Override
    @Transactional(readOnly = true)
    public Optional<RunLeaseStatus> findRunStatus(UUID id) {
        return findById(id).map(run -> new RunLeaseStatus(
                run.id(),
                run.status(),
                run.sessionId(),
                run.userId(),
                run.workspaceId(),
                run.createdAt(),
                run.updatedAt()));
    }
    @Override
    public boolean isActiveStatus(String status) {
        return ChatRunRepository.ACTIVE_LEASE_STATUSES.contains(status);
    }
    @Transactional(readOnly = true)
    public Optional<UUID> agentPrincipalIdByRunId(String runId) {
        return chatRuns.findById(UUID.fromString(runId))
                .flatMap(run -> Optional.ofNullable(run.getAgentPrincipalId()));
    }
    @Transactional(readOnly = true)
    public Optional<ChatRunStatusView> findLatestBySession(String sessionId) {
        return chatRuns.findFirstBySessionIdOrderByCreatedAtDescIdDesc(sessionId)
                .map(ChatRunStatusReadService::toView);
    }
    public static boolean isActiveLeaseStatus(String status) {
        return ChatRunRepository.ACTIVE_LEASE_STATUSES.contains(status);
    }
    private static ChatRunStatusView toView(com.cc01cc.p.xihe.cp.chat.entity.ChatRun run) {
        return new ChatRunStatusView(
                run.getId(),
                run.getStatus(),
                run.getSessionId(),
                run.getUserId(),
                run.getWorkspaceId(),
                run.getCreatedAt(),
                run.getUpdatedAt());
    }
}
