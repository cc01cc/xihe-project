package com.cc01cc.p.xihe.cp.skill;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;

@Service
public class SkillLibraryService {
    public static final String SKILL_NOT_FOUND = "SKILL_NOT_FOUND";
    public static final String SKILL_IMPORT_FORBIDDEN = "SKILL_IMPORT_FORBIDDEN";
    private final SkillRepository skillRepository;
    private final SkillBindingService bindingService;
    private final SkillAccessGuard guard;
    public SkillLibraryService(SkillRepository skillRepository, SkillBindingService bindingService,
                               SkillAccessGuard guard) {
        this.skillRepository = skillRepository;
        this.bindingService = bindingService;
        this.guard = guard;
    }
    public List<Skill> list(String definitionScopeType, UUID workspaceId) {
        guard.requireActor();
        if (Skill.DEFINITION_SCOPE_INSTANCE.equals(definitionScopeType)) {
            return skillRepository.findByDefinitionScope(Skill.DEFINITION_SCOPE_INSTANCE, null);
        }
        if (Skill.DEFINITION_SCOPE_USER.equals(definitionScopeType)) {
            if (workspaceId != null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "workspaceId must be absent for the personal library");
            }
            return skillRepository.findByPersonalScope(UUID.fromString(guard.requireActor()));
        }
        if (!Skill.DEFINITION_SCOPE_WORKSPACE.equals(definitionScopeType)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "definitionScope must be instance, workspace or user");
        }
        if (workspaceId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "workspaceId is required for a workspace listing");
        }
        return guard.canSeeWorkspace(workspaceId)
                ? skillRepository.findByDefinitionScope(Skill.DEFINITION_SCOPE_WORKSPACE, workspaceId)
                : List.of();
    }
    public Skill require(UUID skillId) {
        guard.requireActor();
        Skill skill = skillRepository.findById(skillId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, SKILL_NOT_FOUND,
                        "skill not found"));
        boolean visible = Skill.DEFINITION_SCOPE_INSTANCE.equals(skill.getDefinitionScopeType())
                || (Skill.DEFINITION_SCOPE_WORKSPACE.equals(skill.getDefinitionScopeType())
                        && guard.canSeeWorkspace(skill.getDefinitionScopeId()))
                || (Skill.DEFINITION_SCOPE_USER.equals(skill.getDefinitionScopeType())
                        && guard.isPersonalOwner(skill.getDefinitionScopeUserId()));
        if (!visible) {
            throw new CpApiException(HttpStatus.NOT_FOUND, SKILL_NOT_FOUND, "skill not found");
        }
        return skill;
    }
    public List<SkillBinding> bindingsOf(UUID skillId) {
        return bindingService.listForSkill(require(skillId).getId());
    }
    @Transactional
    public void delete(UUID skillId) {
        Skill skill = require(skillId);
        if (!guard.canWriteDefinitionScope(skill.getDefinitionScopeType(),
                skill.getDefinitionScopeId())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, SKILL_IMPORT_FORBIDDEN,
                    "you may not delete from this skill library");
        }
        skillRepository.delete(skill);
    }
}
