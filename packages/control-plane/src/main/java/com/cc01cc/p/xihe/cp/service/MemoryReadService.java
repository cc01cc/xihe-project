package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.repository.AgentMemoryRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
                AgentMemory.STATE_ACTIVE);
    }
}
