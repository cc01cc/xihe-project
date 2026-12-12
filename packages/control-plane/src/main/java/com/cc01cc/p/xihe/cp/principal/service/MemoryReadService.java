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

@Service
public class MemoryReadService {
    private final AgentMemoryRepository memories;
    public MemoryReadService(AgentMemoryRepository memories) {
        this.memories = memories;
    }
    @Transactional(readOnly = true)
    public List<AgentMemory> injectableAgentMemories(UUID principalId) {
        if (principalId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "memory subject (principalId) is required");
        }
        return memories.findInjectableAgentMemories(AgentMemory.OWNER_KIND_AGENT, principalId,
                AgentMemory.STATE_ACTIVE, now());
    }
    @Transactional(readOnly = true)
    public List<AgentMemory> injectableUserMemories(UUID userId) {
        if (userId == null) {
            return List.of();
        }
        return memories.findInjectableUserMemories(AgentMemory.OWNER_KIND_USER, userId,
                AgentMemory.STATE_ACTIVE, now());
    }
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
