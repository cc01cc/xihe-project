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

@Service
public class AgentMemoryPromotionService {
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
    public record Review(UUID memoryId, String content, String actorId, String reason) {}
    public record BatchApproval(List<UUID> memoryIds, String actorId, String reason) {}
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
