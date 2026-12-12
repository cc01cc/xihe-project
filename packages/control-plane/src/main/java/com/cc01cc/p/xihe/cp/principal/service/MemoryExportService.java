package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.MemoryRef;
import jakarta.persistence.EntityManager;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class MemoryExportService {
    public static final String RESOURCE_TYPE = AgentMemoryService.RESOURCE_TYPE;
    private final EntityManager entityManager;
    private final AuditLogger auditLogger;
    private final ObjectMapper objectMapper;
    public MemoryExportService(EntityManager entityManager, AuditLogger auditLogger,
                               ObjectMapper objectMapper) {
        this.entityManager = entityManager;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
    }
    public record MemoryExport(String format, UUID userId, Instant exportedAt,
                               List<ExportedMemory> memories) {
    }
    public record ExportedMemory(
            UUID id,
            String ownerKind,
            UUID principalId,
            UUID subjectUserId,
            String content,
            String origin,
            String sourceRef,
            String lifecycleState,
            boolean pinned,
            Float importance,
            Float confidence,
            Instant createdAt,
            Instant updatedAt,
            List<ExportedRef> refs) {
    }
    public record ExportedRef(String refKind, String refId, UUID workspaceId, UUID sessionId,
                              UUID runId, Instant createdAt) {
    }
    @Transactional(readOnly = true)
    public MemoryExport export(UUID userId) {
        requireUser(userId);
        List<AgentMemory> rows = ownedLiveRows(userId);
        List<ExportedMemory> memories = new ArrayList<>(rows.size());
        for (AgentMemory row : rows) {
            List<ExportedRef> refs = refsOf(row.getId()).stream()
                    .map(ref -> new ExportedRef(ref.getRefKind(), ref.getRefId(),
                            ref.getWorkspaceId(), ref.getSessionId(), ref.getRunId(),
                            ref.getCreatedAt()))
                    .toList();
            memories.add(new ExportedMemory(row.getId(), row.getOwnerKind(), row.getPrincipalId(),
                    row.getSubjectUserId(), row.getContent(), row.getOrigin(), row.getSourceRef(),
                    row.getLifecycleState(), row.isPinned(), row.getImportance(), row.getConfidence(),
                    row.getCreatedAt(), row.getUpdatedAt(), refs));
        }
        return new MemoryExport("json", userId, Instant.now(), List.copyOf(memories));
    }
    @Transactional
    public void delete(UUID userId, UUID memoryId) {
        requireUser(userId);
        Objects.requireNonNull(memoryId, "memoryId");
        AgentMemory row = ownedLiveRow(userId, memoryId);
        int refCount = invalidateRefs(row.getId());
        row.setDeletedAt(Instant.now());
        row.setPinned(false);
        row.setPinnedBy(null);
        entityManager.merge(row);
        entityManager.flush();
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("contentSha256", row.getContentSha256());
        detail.put("refCount", refCount);
        detail.put("reason", "user_memory_delete");
        auditLogger.recordDurableChange(userId.toString(), null,
                AgentMemoryService.AUDIT_DELETED, RESOURCE_TYPE, row.getId().toString(),
                detail.toString());
    }
    private List<AgentMemory> ownedLiveRows(UUID userId) {
        return entityManager.createQuery("""
                SELECT memory FROM AgentMemory memory
                WHERE memory.deletedAt IS NULL
                  AND memory.lifecycleState <> :candidate
                  AND memory.lifecycleState <> :invalidated
                  AND (
                        (memory.ownerKind = :userKind AND memory.userId = :userId)
                     OR (memory.ownerKind = :agentUserKind AND memory.subjectUserId = :userId)
                  )
                ORDER BY memory.createdAt ASC, memory.id ASC
                """, AgentMemory.class)
                .setParameter("candidate", AgentMemory.STATE_CANDIDATE)
                .setParameter("invalidated", AgentMemory.STATE_INVALIDATED)
                .setParameter("userKind", AgentMemory.OWNER_KIND_USER)
                .setParameter("agentUserKind", AgentMemory.OWNER_KIND_AGENT_USER)
                .setParameter("userId", userId)
                .getResultList();
    }
    private AgentMemory ownedLiveRow(UUID userId, UUID memoryId) {
        return entityManager.createQuery("""
                SELECT memory FROM AgentMemory memory
                WHERE memory.id = :memoryId
                  AND memory.deletedAt IS NULL
                  AND memory.lifecycleState <> :candidate
                  AND memory.lifecycleState <> :invalidated
                  AND (
                        (memory.ownerKind = :userKind AND memory.userId = :userId)
                     OR (memory.ownerKind = :agentUserKind AND memory.subjectUserId = :userId)
                  )
                """, AgentMemory.class)
                .setParameter("memoryId", memoryId)
                .setParameter("candidate", AgentMemory.STATE_CANDIDATE)
                .setParameter("invalidated", AgentMemory.STATE_INVALIDATED)
                .setParameter("userKind", AgentMemory.OWNER_KIND_USER)
                .setParameter("agentUserKind", AgentMemory.OWNER_KIND_AGENT_USER)
                .setParameter("userId", userId)
                .getResultStream()
                .findFirst()
                .orElseThrow(MemoryExportService::notFound);
    }
    private List<MemoryRef> refsOf(UUID memoryId) {
        List<MemoryRef> refs = entityManager.createQuery("""
                SELECT ref FROM MemoryRef ref
                WHERE ref.memoryId = :memoryId
                ORDER BY ref.createdAt ASC, ref.id ASC
                """, MemoryRef.class)
                .setParameter("memoryId", memoryId)
                .getResultList();
        return refs == null ? List.of() : refs;
    }
    private int invalidateRefs(UUID memoryId) {
        List<MemoryRef> refs = refsOf(memoryId);
        for (MemoryRef ref : refs) {
            ref.setLocator(null);
            ref.setExcerptHash(null);
            entityManager.merge(ref);
        }
        return refs.size();
    }
    private static void requireUser(UUID userId) {
        if (userId == null) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
    }
    private static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "MEMORY_NOT_FOUND",
                "Memory entry not found");
    }
}
