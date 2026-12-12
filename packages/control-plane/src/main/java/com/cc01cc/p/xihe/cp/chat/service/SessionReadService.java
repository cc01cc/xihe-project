package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * The Session-domain minimal-field read used by
 * authorization/judgment callers (grant principal path, tiered query chain).
 * Leaf component — only {@link SessionRepository} and the
 * {@link SessionParticipantRepository} default-TO lookup are injected, so consumers
 * in policy/ never reach back through the application-service graph (no provider
 * cycle) and still get a bounded view, never a {@code Session} entity.
 */
@Service
public class SessionReadService {

    private final SessionRepository sessionRepository;
    private final SessionParticipantRepository sessionParticipants;

    public SessionReadService(SessionRepository sessionRepository,
                              SessionParticipantRepository sessionParticipants) {
        this.sessionRepository = sessionRepository;
        this.sessionParticipants = sessionParticipants;
    }

    /** Fields needed to validate provenance chains and evaluate session caps. */
    public record SessionPathView(
            UUID id,
            String userId,
            String workspaceId,
            String agentPrincipalId,
            UUID spawnedFromSessionId,
            UUID spawnedFromRunId,
            Instant spawnedAt,
            String kind) {}

    @Transactional(readOnly = true)
    public Optional<SessionPathView> findById(UUID id) {
        return sessionRepository.findById(id).map(session -> {
            // The path view's identity is the default-TO participant row — the
            // sessions.agent_principal_id column no longer exists.
            UUID agentPrincipalId = sessionParticipants.defaultToPrincipalId(session.getId()).orElse(null);
            return new SessionPathView(
                    session.getId(),
                    session.getUserId(),
                    session.getWorkspaceId(),
                    agentPrincipalId == null ? null : agentPrincipalId.toString(),
                    session.getSpawnedFromSessionId(),
                    session.getSpawnedFromRunId(),
                    session.getSpawnedAt(),
                    session.getKind());
        });
    }

    /**
     * The minimal routing fields the LLM summary hop needs
     * (provider connection, revision and model routing); never the Session
     * entity.
     */
    public record SummaryRoutingView(
            String providerConnectionId,
            Long connectionRevision,
            String modelProvider,
            String modelName) {}

    @Transactional(readOnly = true)
    public Optional<SummaryRoutingView> findSummaryRouting(UUID id) {
        return sessionRepository.findById(id).map(session -> new SummaryRoutingView(
                session.getProviderConnectionId(),
                session.getConnectionRevision(),
                session.getModelProvider(),
                session.getModelName()));
    }
}
