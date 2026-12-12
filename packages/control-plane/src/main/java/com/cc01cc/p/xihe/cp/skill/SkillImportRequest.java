package com.cc01cc.p.xihe.cp.skill;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.UUID;

public record SkillImportRequest(DefinitionScope definitionScope, List<SkillImportItem> skills) {
    public record DefinitionScope(String type, UUID workspaceId) {}
    public SkillImportService.DefinitionScope toServiceScope(UUID callerUserId) {
        if (definitionScope == null || definitionScope.type() == null) {
            return null;
        }
        String type = definitionScope.type();
        UUID workspaceId = definitionScope.workspaceId();
        if (Skill.DEFINITION_SCOPE_INSTANCE.equals(type)) {
            requireAbsentWorkspaceId(type, workspaceId);
            return SkillImportService.DefinitionScope.instance();
        }
        if (Skill.DEFINITION_SCOPE_WORKSPACE.equals(type)) {
            if (workspaceId == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "definitionScope.workspaceId is required when type is workspace");
            }
            return SkillImportService.DefinitionScope.workspace(workspaceId);
        }
        if (Skill.DEFINITION_SCOPE_USER.equals(type)) {
            requireAbsentWorkspaceId(type, workspaceId);
            if (callerUserId == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "the personal layer needs an authenticated caller");
            }
            return SkillImportService.DefinitionScope.user(callerUserId);
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "definitionScope.type must be instance, workspace or user");
    }
    private static void requireAbsentWorkspaceId(String type, UUID workspaceId) {
        if (workspaceId != null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "definitionScope.workspaceId must be absent when type is " + type);
        }
    }
}
