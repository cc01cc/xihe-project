package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import org.springframework.http.HttpStatus;

import java.util.UUID;

/**
 * task-1917: the stateless validation rules of a memory write. The owner tuple must be exactly one
 * of the three V267 shapes; the authorization workspace is required; the channel vocabulary is the
 * frozen explicit/passive pair; the content bound is the D29-33 bound.
 */
final class MemoryWriteRules {

    private MemoryWriteRules() {}

    static AgentMemoryService.MemoryOwner requireOwner(AgentMemoryService.MemoryOwner owner) {
        if (owner == null) {
            throw invalid("memory owner is required");
        }
        String kind = owner.ownerKind();
        if (!AgentMemory.OWNER_KIND_USER.equals(kind)
                && !AgentMemory.OWNER_KIND_AGENT.equals(kind)
                && !AgentMemory.OWNER_KIND_AGENT_USER.equals(kind)) {
            throw invalid("memory owner kind must be user, agent, or agent_user");
        }
        boolean userShape = AgentMemory.OWNER_KIND_USER.equals(kind)
                ? owner.userId() != null && owner.principalId() == null && owner.subjectUserId() == null
                : owner.userId() == null;
        boolean principalShape = AgentMemory.OWNER_KIND_AGENT.equals(kind)
                ? owner.principalId() != null && owner.subjectUserId() == null
                : true;
        boolean agentUserShape = AgentMemory.OWNER_KIND_AGENT_USER.equals(kind)
                ? owner.principalId() != null && owner.subjectUserId() != null
                : true;
        if (!userShape || !principalShape || !agentUserShape) {
            throw invalid("memory owner coordinates do not match the " + kind + " shape");
        }
        return owner;
    }

    static void requireAuthzContext(AgentMemoryService.MemoryOwner owner, UUID authzWorkspaceId) {
        if (owner == null || authzWorkspaceId == null) {
            throw invalid("memory writes require an owner and an authorization workspace");
        }
    }

    static String requireExplicitOrigin(String origin) {
        if (origin == null || !AgentMemory.V1_WRITE_ORIGINS.contains(origin)) {
            throw invalid("memory origin must be one of " + AgentMemory.V1_WRITE_ORIGINS
                    + "; passive memory writes are not available in v1");
        }
        return origin;
    }

    static String requirePassiveOrigin(String origin) {
        if (origin == null || !AgentMemory.PASSIVE_WRITE_ORIGINS.contains(origin)) {
            throw invalid("passive memory origin must be one of " + AgentMemory.PASSIVE_WRITE_ORIGINS);
        }
        return origin;
    }

    static String requireSourceRef(String sourceRef) {
        return requireBounded("memory sourceRef", sourceRef, AgentMemory.MAX_SOURCE_REF_LENGTH);
    }

    static String normalizeContent(String content) {
        String normalized = AgentMemoryNormalizer.normalize(content);
        if (normalized.isEmpty()) {
            throw invalid("memory content must contain at least one visible character");
        }
        if (normalized.length() > AgentMemory.MAX_CONTENT_LENGTH) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "MEMORY_CONTENT_TOO_LONG",
                    "memory content must be at most " + AgentMemory.MAX_CONTENT_LENGTH
                            + " characters after normalisation");
        }
        return normalized;
    }

    static String requireBounded(String label, String value, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw invalid(label + " must be 1.." + maxLength + " characters");
        }
        return value;
    }

    static String optionalBounded(String label, String value, int maxLength) {
        if (value == null) {
            return null;
        }
        if (value.isBlank() || value.length() > maxLength) {
            throw invalid(label + " must be 1.." + maxLength + " characters");
        }
        return value;
    }

    static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
