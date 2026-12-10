package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * task-1931: the durable {@code memory_injected} audit row.
 *
 * <p>Only identifiers and decisions are recorded: runId, principal, owner kind, memory ids,
 * budget readings and filtered counts. The content is never copied, and neither are ref locators
 * or excerpts, so an audit read cannot become a second memory read face.</p>
 */
@Component
public class MemoryInjectionAudit {

    public static final String ACTION = "memory_injected";
    public static final String RESOURCE_TYPE = AgentMemoryService.RESOURCE_TYPE;

    private final AuditLogger auditLogger;
    private final ObjectMapper objectMapper;

    public MemoryInjectionAudit(AuditLogger auditLogger, ObjectMapper objectMapper) {
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
    }

    public void record(String actorUserId, UUID workspaceId, String runId, UUID principalId,
                       String status, List<AgentMemory> admitted, int maxEntries, int maxTokens,
                       int usedTokens, boolean truncated, int filteredCount, String reason) {
        ObjectNode detail = objectMapper.createObjectNode();
        if (runId != null && !runId.isBlank()) {
            detail.put("runId", runId);
        }
        detail.put("principalId", principalId == null ? null : principalId.toString());
        detail.put("status", status);
        Set<String> ownerKinds = new LinkedHashSet<>();
        if (admitted != null) {
            for (AgentMemory memory : admitted) {
                if (memory != null && memory.getOwnerKind() != null) {
                    ownerKinds.add(memory.getOwnerKind());
                }
            }
        }
        detail.put("ownerKind", ownerKinds.size() == 1
                ? ownerKinds.iterator().next()
                : ownerKinds.isEmpty() ? null : "mixed");
        ArrayNode kindNodes = detail.putArray("ownerKinds");
        ownerKinds.forEach(kindNodes::add);
        detail.put("count", admitted == null ? 0 : admitted.size());
        detail.put("filteredCount", filteredCount);
        detail.put("maxEntries", maxEntries);
        detail.put("maxTokens", maxTokens);
        detail.put("usedTokens", usedTokens);
        detail.put("truncated", truncated);
        detail.put("reason", reason);
        ArrayNode ids = detail.putArray("memoryIds");
        if (admitted != null) {
            for (AgentMemory memory : admitted) {
                if (memory != null && memory.getId() != null) {
                    ids.add(memory.getId().toString());
                }
            }
        }
        String actor = actorUserId == null ? TenantContext.getUserId() : actorUserId;
        auditLogger.recordDurableChange(
                actor,
                workspaceId == null ? null : workspaceId.toString(),
                ACTION, RESOURCE_TYPE, principalId == null ? null : principalId.toString(),
                detail.toString());
    }
}
