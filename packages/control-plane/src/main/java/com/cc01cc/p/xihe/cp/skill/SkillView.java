package com.cc01cc.p.xihe.cp.skill;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public record SkillView(UUID skillId, String name, DefinitionScopeView definitionScope,
                        String description, int bodyTokensEst, boolean oversize, boolean trusted,
                        String sourcePath, String contentHash, int version,
                        List<SkillAttachmentView> attachments, String body, Instant createdAt,
                        Instant updatedAt) {
    public record DefinitionScopeView(
            String type,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID workspaceId) {
    }
    public static SkillView from(Skill skill, boolean includeBody) {
        return new SkillView(
                skill.getId(),
                skill.getName(),
                new DefinitionScopeView(skill.getDefinitionScopeType(), skill.getDefinitionScopeId()),
                skill.getDescription(),
                skill.getBodyTokensEst(),
                skill.isOversize(),
                skill.isTrusted(),
                skill.getSourcePath(),
                skill.getContentHash(),
                skill.getVersion(),
                attachments(skill.getAttachments()),
                includeBody ? skill.getBody() : null,
                skill.getCreatedAt(),
                skill.getUpdatedAt());
    }
    static List<SkillAttachmentView> attachments(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<SkillAttachmentView> views = new ArrayList<>();
        for (JsonNode entry : node) {
            if (!entry.isObject()) {
                continue;
            }
            String path = entry.path("path").asText(null);
            if (path == null) {
                continue;
            }
            views.add(new SkillAttachmentView(
                    path,
                    entry.path("sizeBytes").asLong(0),
                    entry.path("sha256").asText(""),
                    entry.path("kind").asText(SkillAttachmentView.KIND_REFERENCE)));
        }
        return List.copyOf(views);
    }
}
