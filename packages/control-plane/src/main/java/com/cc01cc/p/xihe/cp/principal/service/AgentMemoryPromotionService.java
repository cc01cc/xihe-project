package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.AgentMemoryPromotionProperties;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The only candidate → active seam that is not an explicit re-write.
 *
 * <p>The write service already promotes a candidate when an explicit channel (tool/ui/cli)
 * re-asserts the exact same content. That is one of the three allowed paths. This service owns the
 * other two and the human corrections that keep the candidate pool honest:</p>
 * <ol>
 *   <li><b>user confirmation</b> — a candidate a person reviewed; the body may be edited in the
 *       same call, and the row keeps its identity while its content hash and refs move with it;</li>
 *   <li><b>administrator batch approval</b> — several reviewed candidates in one audited call;</li>
 *   <li><b>low-risk automatic promotion</b> — off by default; when a deployment turns it on, only
 *       a candidate at or above the configured confidence, carrying structured refs and not in a
 *       sensitive memory kind is eligible. The rule is not a second write path: it still calls the
 *       same state transition as a human confirmation.</li>
 * </ol>
 *
 * <p>Rejection is an {@code STATE_INVALIDATED} transition with a reason; it is never a delete. Editing
 * is an in-place content change on a still-candidate row; merging retires both sources into one
 * survivor by moving the loser to {@code STATE_SUPERSEDED} and pointing it at the survivor. The row
 * count is monotonic: no path in this class removes a row, so every decision stays auditable after the
 * fact.</p>
 */
@Service
public class AgentMemoryPromotionService {

    /** Why a candidate left the pool or became visible; stored in the durable audit detail. */
    public enum Decision {
        USER_CONFIRMED("user_confirmed"),
        ADMIN_APPROVED("admin_approved"),
        LOW_RISK("low_risk_rule"),
        REJECTED("rejected"),
        MERGED("merged");

        private final String wire;

        Decision(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    public static final String AUDIT_REJECTED = "memory_rejected";
    public static final String AUDIT_MERGED = "memory_merged";
    public static final String AUDIT_LOW_RISK = "memory_low_risk_promoted";

    private final AgentMemoryRepository memories;
    private final MemoryRefRepository refs;
    private final MemoryWriteService writes;
    private final AgentMemoryPromotionProperties properties;
    private final AuditLogger auditLogger;
    private final ObjectMapper objectMapper;

    public AgentMemoryPromotionService(AgentMemoryRepository memories, MemoryRefRepository refs,
                                  MemoryWriteService writes, AgentMemoryPromotionProperties properties,
                                  AuditLogger auditLogger, ObjectMapper objectMapper) {
        this.memories = memories;
        this.refs = refs;
        this.writes = writes;
        this.properties = properties;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
    }

    /** A candidate's human decision. {@code content} is nullable: a confirmation may keep the text. */
    public record Review(UUID memoryId, String content, String actorId, String reason) {}

    /** One administrator batch: the same decision over a reviewed set, each in its own audit row. */
    public record BatchApproval(List<UUID> memoryIds, String actorId, String reason) {}

    /**
     * A user confirms a candidate. A candidate at the same id that is still {@code candidate} moves
     * to {@code active}; content, if supplied, is normalised and the hash recomputed before the
     * transition, so the active row can never keep a stale content key.
     */
    @Transactional
    public AgentMemory confirm(Review review, AgentMemoryService.MemoryOwner owner,
                               UUID authzWorkspaceId, String actorId) {
        AgentMemory row = requireCandidate(owner, review.memoryId());
        if (review.content() != null) {
            String normalized = MemoryWriteRules.normalizeContent(review.content());
            String hash = AgentMemoryNormalizer.sha256Hex(normalized);
            Optional<AgentMemory> collision = writes.findLiveOwnerRow(owner, hash);
            if (collision.isPresent() && !collision.get().getId().equals(row.getId())) {
                throw new CpApiException(HttpStatus.CONFLICT, "MEMORY_DUPLICATE",
                        "An identical memory assertion already exists for this owner");
            }
            row.setContent(normalized);
            row.setContentSha256(hash);
        }
        return promote(row, Decision.USER_CONFIRMED, actorId, authzWorkspaceId);
    }

    /** Administrator batch: every id is checked against the same owner before any transition. */
    @Transactional
    public List<AgentMemory> approve(BatchApproval approval, AgentMemoryService.MemoryOwner owner,
                                     UUID authzWorkspaceId, String actorId) {
        Objects.requireNonNull(approval, "approval");
        if (approval.memoryIds() == null || approval.memoryIds().isEmpty()) {
            throw MemoryWriteRules.invalid("a batch approval requires at least one memory id");
        }
        List<AgentMemory> rows = approval.memoryIds().stream()
                .map(id -> requireCandidate(owner, id))
                .toList();
        return rows.stream()
                .map(row -> promote(row, Decision.ADMIN_APPROVED, actorId, authzWorkspaceId))
                .toList();
    }

    /**
     * Rejection: {@code invalidated} plus a reason. The row and its refs stay; a pinned candidate
     * cannot exist (the pin check requires {@code pinned ⇒ active}), so there is no pin to clear.
     */
    @Transactional
    public AgentMemory reject(Review review, AgentMemoryService.MemoryOwner owner,
                              UUID authzWorkspaceId, String actorId) {
        AgentMemory row = requireCandidate(owner, review.memoryId());
        String reason = MemoryWriteRules.optionalBounded("memory rejection reason",
                review.reason(), 128);
        row.setLifecycleState(AgentMemory.STATE_INVALIDATED);
        AgentMemory saved = memories.saveAndFlush(row);
        audit(Decision.REJECTED, saved, actorId, authzWorkspaceId,
                reason == null ? AUDIT_REJECTED : reason);
        return saved;
    }

    /**
     * Merge: the survivor keeps its identity, the loser enters {@code STATE_SUPERSEDED} and points at
     * the survivor. The survivor must itself be a candidate so the merge cannot resurrect an
     * invalidated row or move a live visible assertion by accident.
     */
    @Transactional
    public AgentMemory merge(AgentMemoryService.MemoryOwner owner, UUID survivorId, UUID mergedId,
                             UUID authzWorkspaceId, String actorId, String reason) {
        if (Objects.equals(survivorId, mergedId)) {
            throw MemoryWriteRules.invalid("a merge needs two distinct candidates");
        }
        AgentMemory survivor = requireCandidate(owner, survivorId);
        AgentMemory merged = requireCandidate(owner, mergedId);
        merged.setLifecycleState(AgentMemory.STATE_SUPERSEDED);
        merged.setSupersedesMemoryId(survivor.getId());
        AgentMemory saved = memories.saveAndFlush(merged);
        audit(Decision.MERGED, saved, actorId, authzWorkspaceId,
                MemoryWriteRules.optionalBounded("memory merge reason", reason, 128));
        return survivor;
    }

    /**
     * The low-risk rule, applied over a caller-supplied candidate set. No admin call is required;
     * every transition is still audited, and a candidate that fails any predicate is left alone.
     */
    @Transactional
    public List<AgentMemory> promoteLowRisk(List<UUID> memoryIds,
                                            AgentMemoryService.MemoryOwner owner,
                                            UUID authzWorkspaceId, String actorId) {
        if (!properties.isLowRiskEnabled() || memoryIds == null || memoryIds.isEmpty()) {
            return List.of();
        }
        return memoryIds.stream()
                .map(id -> requireCandidate(owner, id))
                .filter(this::eligibleForLowRisk)
                .map(row -> promote(row, Decision.LOW_RISK, actorId, authzWorkspaceId))
                .toList();
    }

    private boolean eligibleForLowRisk(AgentMemory row) {
        if (row.getConfidence() == null || row.getConfidence() < properties.getMinimumConfidence()) {
            return false;
        }
        if (MemoryInjectionPrivacyService.isSensitiveKind(row)) {
            return false;
        }
        return row.getId() != null && refs.countByMemoryId(row.getId()) > 0;
    }

    /**
     * The passive-origin check forbids a {@code passive.%} origin from ever being {@code active},
     * so a promotion is
     * always a <b>channel rewrite plus state transition</b>:
     * an explicit channel promotes the same row by rewriting its origin together with the state.
     *
     * <p>The channel is not cosmetic — the wire buckets it into "manual" vs "run". A human
     * confirmation/batch is {@code ui}; the low-risk rule is an operator-configured policy, so it
     * attributes to {@code cli}. The audit row separately records which decision actually ran, so
     * "a rule promoted it" stays distinguishable from "a person approved it".</p>
     */
    private AgentMemory promote(AgentMemory row, Decision decision, String actorId,
                                UUID authzWorkspaceId) {
        row.setOrigin(decision == Decision.LOW_RISK
                ? AgentMemory.ORIGIN_CLI : AgentMemory.ORIGIN_UI);
        row.setLifecycleState(AgentMemory.STATE_ACTIVE);
        AgentMemory saved = memories.saveAndFlush(row);
        audit(decision, saved, actorId, authzWorkspaceId, null);
        return saved;
    }

    private AgentMemory requireCandidate(AgentMemoryService.MemoryOwner owner, UUID memoryId) {
        if (owner == null || memoryId == null) {
            throw MemoryWriteRules.invalid("a candidate decision requires an owner and a memory id");
        }
        AgentMemory row = requireOwnerRow(owner, memoryId);
        if (!AgentMemory.STATE_CANDIDATE.equals(row.getLifecycleState())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "MEMORY_NOT_FOUND",
                    "Memory entry is not a candidate");
        }
        return row;
    }

    private AgentMemory requireOwnerRow(AgentMemoryService.MemoryOwner owner, UUID memoryId) {
        AgentMemory row = memories.findById(memoryId).orElseThrow(AgentMemoryPromotionService::notFound);
        MemoryWriteRules.requireOwner(owner);
        boolean matches = switch (owner.ownerKind()) {
            case AgentMemory.OWNER_KIND_USER -> OwnerMatch.USER.matches(owner, row);
            case AgentMemory.OWNER_KIND_AGENT -> OwnerMatch.AGENT.matches(owner, row);
            case AgentMemory.OWNER_KIND_AGENT_USER -> OwnerMatch.AGENT_USER.matches(owner, row);
            default -> false;
        };
        if (!matches || row.getDeletedAt() != null) {
            throw notFound();
        }
        return row;
    }

    private void audit(Decision decision, AgentMemory row, String actorId, UUID authzWorkspaceId,
                       String reason) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("decision", decision.wire());
        detail.put("contentSha256", row.getContentSha256());
        detail.put("slotKey", row.getSlotKey());
        detail.put("conflictGroupId", row.getConflictGroupId() == null
                ? null : row.getConflictGroupId().toString());
        detail.put("confidence", row.getConfidence());
        if (reason != null) {
            detail.put("reason", reason);
        }
        String action = switch (decision) {
            case REJECTED -> AUDIT_REJECTED;
            case MERGED -> AUDIT_MERGED;
            case LOW_RISK -> AUDIT_LOW_RISK;
            default -> AgentMemoryService.AUDIT_PROMOTED;
        };
        auditLogger.recordDurableChange(actorId, authzWorkspaceId.toString(), action,
                AgentMemoryService.RESOURCE_TYPE, row.getId().toString(), detail.toString());
    }

    private static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "MEMORY_NOT_FOUND", "Memory entry not found");
    }

    /** Cached per-call shape test; the entity columns are the authority, not a second tuple type. */
    private enum OwnerMatch {
        USER {
            @Override
            boolean matches(AgentMemoryService.MemoryOwner owner, AgentMemory row) {
                return AgentMemory.OWNER_KIND_USER.equals(row.getOwnerKind())
                        && Objects.equals(owner.userId(), row.getUserId());
            }
        },
        AGENT {
            @Override
            boolean matches(AgentMemoryService.MemoryOwner owner, AgentMemory row) {
                return AgentMemory.OWNER_KIND_AGENT.equals(row.getOwnerKind())
                        && Objects.equals(owner.principalId(), row.getPrincipalId());
            }
        },
        AGENT_USER {
            @Override
            boolean matches(AgentMemoryService.MemoryOwner owner, AgentMemory row) {
                return AgentMemory.OWNER_KIND_AGENT_USER.equals(row.getOwnerKind())
                        && Objects.equals(owner.principalId(), row.getPrincipalId())
                        && Objects.equals(owner.subjectUserId(), row.getSubjectUserId());
            }
        };

        abstract boolean matches(AgentMemoryService.MemoryOwner owner, AgentMemory row);
    }
}
