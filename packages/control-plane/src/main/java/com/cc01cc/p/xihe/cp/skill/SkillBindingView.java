package com.cc01cc.p.xihe.cp.skill;

import java.time.Instant;
import java.util.UUID;

public record SkillBindingView(UUID bindingId, UUID skillId, String subjectType, UUID subjectId,
                               String scopeType, UUID scopeId, UUID createdByUserId,
                               Instant createdAt) {
    public static SkillBindingView from(SkillBinding binding) {
        return new SkillBindingView(
                binding.getId(),
                binding.getSkillId(),
                binding.getSubjectType(),
                binding.getSubjectId(),
                binding.getScopeType(),
                binding.getScopeId(),
                binding.getCreatedByUserId(),
                binding.getCreatedAt());
    }
}
