package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * task-2007: the single read face for injectable memory.
 *
 * <p>The injection path used to call {@link AgentMemoryRepository} directly, which made every new
 * lifecycle state a chance for one caller to forget a predicate. This service owns the complete
 * selection rule: one agent owner, {@code lifecycle_state=active}, not soft-deleted, and explicitly
 * {@code injectable=true}. Candidates and the failure states ({@code stale}, {@code superseded},
 * {@code invalidated}) are therefore absent before any budget or ordering logic runs.</p>
 *
 * <p>task-1917 adds the declared validity window to the same rule: a row past {@code expiresAt}/
 * {@code validTo}, or before its {@code validFrom}, is not injected even while its lifecycle state is
 * still {@code active}. The predicate reads the JVM clock once per call; tests seed timestamps on
 * either side of the current instant instead of waiting for a sweep.</p>
 *
 * <p>This is a read service on purpose: source-resource invalidation is a write and belongs to
 * {@link AgentMemoryService#invalidateReferencedMemories}. Keeping the two apart prevents a read
 * refactor from silently acquiring mutation authority.</p>
 */
@Service
public class MemoryReadService {

    private final AgentMemoryRepository memories;

    public MemoryReadService(AgentMemoryRepository memories) {
        this.memories = memories;
    }

    /**
     * The only rows that may enter the agent memory injection slot.
     *
     * @throws CpApiException 400 when the subject is absent; a missing subject must never widen the
     *     read to another owner
     */
    @Transactional(readOnly = true)
    public List<AgentMemory> injectableAgentMemories(UUID principalId) {
        if (principalId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "memory subject (principalId) is required");
        }
        return memories.findInjectableAgentMemories(AgentMemory.OWNER_KIND_AGENT, principalId,
                AgentMemory.STATE_ACTIVE, now());
    }

    /** task-1931: the subject's own {@code user} partition. */
    @Transactional(readOnly = true)
    public List<AgentMemory> injectableUserMemories(UUID userId) {
        if (userId == null) {
            return List.of();
        }
        return memories.findInjectableUserMemories(AgentMemory.OWNER_KIND_USER, userId,
                AgentMemory.STATE_ACTIVE, now());
    }

    /** task-1931: the shared partition, scoped to this Agent plus this subject user. */
    @Transactional(readOnly = true)
    public List<AgentMemory> injectableAgentUserMemories(UUID principalId, UUID subjectUserId) {
        if (principalId == null || subjectUserId == null) {
            return List.of();
        }
        return memories.findInjectableAgentUserMemories(AgentMemory.OWNER_KIND_AGENT_USER,
                principalId, subjectUserId, AgentMemory.STATE_ACTIVE, now());
    }

    private Instant now() {
        return Instant.now();
    }
}
