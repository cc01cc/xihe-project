package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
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

/**
 * The user's own memory export/delete face.
 *
 * <p>This service deliberately bypasses {@code AgentMemoryService}'s agent-only CRUD. The user
 * partition ({@code owner_kind=user}) and the shared partition ({@code owner_kind=agent_user}) are
 * not the agent principal's memory: the caller is the data subject, so the target user comes only
 * from {@link TenantContext} at the controller boundary. A path/body named user is never trusted.</p>
 *
 * <p>Export and delete share the same ownership predicate:</p>
 * <ul>
 *   <li>{@code owner_kind=user} and {@code user_id = actor};</li>
 *   <li>{@code owner_kind=agent_user} and {@code subject_user_id = actor};</li>
 *   <li>{@code owner_kind=agent} is never included, even when the caller owns the Agent.</li>
 * </ul>
 *
 * <p>Export returns only the owned content plus ref metadata. It never returns a ref
 * {@code locator}, an excerpt hash source, a credential, or another subject's body. The row's
 * {@code source_ref} is provenance metadata already scoped to the row, and is kept because export
 * without provenance is not a usable data-portability answer.</p>
 *
 * <p>Delete is a soft delete. The row stays for the audit trail, while its refs are retargeted to a
 * terminal, non-exportable state in the same transaction. The ref update is expressed as a legal
 * ref mutation rather than a second ref table:</p>
 * <ul>
 *   <li>{@code ref_kind}/{@code ref_id} stay (they are immutable evidence, not a pointer);</li>
 *   <li>{@code locator}/{@code excerpt_hash} are cleared, so no raw locator survives;</li>
 *   <li>{@code workspace_id}/{@code session_id}/{@code run_id} are kept as incident coordinates.</li>
 * </ul>
 * A later lifecycle sweep for the same source still finds the memory, but that memory is already
 * soft-deleted, so invalidation is a no-op. No ref row is physically removed.</p>
 */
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

    /**
     * The exported bundle. {@code format} is deliberately JSON: the wire must not
     * grow a Markdown renderer before the export contract freezes that shape.
     */
    public record MemoryExport(String format, UUID userId, Instant exportedAt,
                               List<ExportedMemory> memories) {
    }

    /**
     * One owned memory. {@code ownerKind} is {@code user} or {@code agent_user}; {@code principalId}
     * is the Agent half of the shared row and {@code subjectUserId} is the data subject.
     */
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

    /**
     * Ref metadata only. {@code locator} and raw excerpt content are intentionally absent.
     */
    public record ExportedRef(String refKind, String refId, UUID workspaceId, UUID sessionId,
                              UUID runId, Instant createdAt) {
    }

    /**
     * Export every live memory owned by the authenticated user. Candidate rows stay out because they
     * were never visible; invalidated rows stay out because their authority was revoked.
     * {@code STATE_STALE} and {@code STATE_SUPERSEDED} rows remain the user's own history and are
     * exportable.
     */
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

    /**
     * Soft-delete one owned memory and invalidate its refs in the same transaction.
     *
     * <p>The id is looked up through the ownership predicate, so a foreign or Agent-private id is
     * indistinguishable from a missing one. The audit carries the hash and ref count only, never
     * the body.</p>
     */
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

    /**
     * Strips the raw locator and invalidates nothing else in the ref row. The ref identity stays as
     * evidence; the memory's {@code deleted_at} already stops injection and later ref sweeps.
     */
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
