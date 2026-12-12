package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.MemoryDecayPolicy;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Periodic TTL/decay sweeper. Expired unpinned rows become {@code STATE_STALE}; nothing is
 * physically deleted.
 *
 * <p>The content dedupe key deliberately keeps {@code STATE_STALE} (it is the transient state
 * a later write may revive); only {@code STATE_INVALIDATED}/{@code STATE_SUPERSEDED} release the key.
 * This sweeper therefore never claims "the content is free again" and never touches pinned rows: a pin
 * means the operator wants it visible, so a declared TTL on a pinned row is ignored until the pin
 * is removed.</p>
 *
 * <p>Idempotency: only rows whose current state is a live, non-pinned state are transitioned. A row
 * that is already {@code stale} is not selected again, so a repeated sweep writes neither a second
 * transition nor a second audit row. The audit detail carries ids/counts and the prior state, never
 * raw memory content.</p>
 */
@Service
public class MemoryDecaySweeper {

    public static final String AUDIT_STALE = "memory_stale";

    private static final List<String> LIVE_STATES = List.of(
            AgentMemory.STATE_ACTIVE, AgentMemory.STATE_CANDIDATE);

    private final AgentMemoryRepository memories;
    private final AuditLogger auditLogger;
    private final ObjectMapper objectMapper;
    private final MemoryDecayPolicy policy;

    @Autowired
    public MemoryDecaySweeper(AgentMemoryRepository memories, AuditLogger auditLogger,
                              ObjectMapper objectMapper, MemoryDecayPolicy policy) {
        this.memories = memories;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
        this.policy = policy;
    }

    /** One sweep; safe to call from a scheduler, an operator command, or a test. */
    @Transactional
    public int sweepExpired(String actorId, UUID authzWorkspaceId) {
        Instant now = Instant.now();
        List<AgentMemory> expired = new ArrayList<>();
        for (AgentMemory memory : memories.findByLifecycleStateInAndDeletedAtIsNull(LIVE_STATES)) {
            if (!memory.isPinned() && isExpired(memory, now, policy)) {
                expired.add(memory);
            }
        }
        if (expired.isEmpty()) {
            return 0;
        }
        Map<UUID, String> previous = new LinkedHashMap<>();
        for (AgentMemory memory : expired) {
            previous.put(memory.getId(), memory.getLifecycleState());
            memory.setLifecycleState(AgentMemory.STATE_STALE);
        }
        memories.saveAllAndFlush(expired);
        if (authzWorkspaceId != null) {
            for (AgentMemory memory : expired) {
                audit(memory, previous.get(memory.getId()), actorId, authzWorkspaceId);
            }
        }
        return expired.size();
    }

    /**
     * Scheduled entry point. The interval key is a deploy-time scheduler setting, not a memory
     * ranking parameter; the memory ranking constants live in {@code cp.memory.*} instead.
     */
    @Scheduled(fixedDelayString = "${cp.memory.decay-sweep-interval-ms:3600000}",
            initialDelayString = "${cp.memory.decay-sweep-initial-delay-ms:60000}")
    public void scheduledSweep() {
        int changed = sweepExpired(null, null);
        if (changed > 0) {
            auditSchedulerRun(changed);
        }
    }

    /** Whether a live row has passed its declared expiry or decay threshold. */
    public static boolean isExpired(AgentMemory memory, Instant now, MemoryDecayPolicy policy) {
        if (memory.getExpiresAt() != null && !memory.getExpiresAt().isAfter(now)) {
            return true;
        }
        if (memory.getValidTo() != null && !memory.getValidTo().isAfter(now)) {
            return true;
        }
        Duration halfLife = policy.halfLife(memory.getDecayClass()).orElse(null);
        if (halfLife == null || memory.getUpdatedAt() == null) {
            return false;
        }
        return Duration.between(memory.getUpdatedAt(), now).compareTo(halfLife) >= 0;
    }

    private void audit(AgentMemory memory, String previousState, String actorId,
                       UUID authzWorkspaceId) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("previousState", previousState);
        detail.put("lifecycleState", memory.getLifecycleState());
        detail.put("expiresAt", memory.getExpiresAt() == null ? null : memory.getExpiresAt().toString());
        detail.put("decayClass", memory.getDecayClass());
        auditLogger.recordDurableChange(actorId, authzWorkspaceId.toString(), AUDIT_STALE,
                AgentMemoryService.RESOURCE_TYPE, memory.getId().toString(), detail.toString());
    }

    private void auditSchedulerRun(int changed) {
        // A scheduler has no caller workspace or user actor. It must not invent either: the row
        // transitions are visible through the normal memory read face and the scheduler log carries
        // the count, so a fake audit actor is worse than an honest absence.
        org.slf4j.LoggerFactory.getLogger(MemoryDecaySweeper.class)
                .info("memory decay sweep marked {} rows stale", changed);
    }
}
