package com.cc01cc.p.xihe.cp.skill;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.UUID;

@Repository
public interface SkillBindingRepository extends JpaRepository<SkillBinding, UUID> {
    @Query("select count(b) from SkillBinding b where b.skillId = :skillId "
            + "and b.subjectType = :subjectType and b.subjectId = :subjectId "
            + "and b.scopeType = :scopeType "
            + "and ((:scopeId is null and b.scopeId is null) or b.scopeId = :scopeId)")
    long countExact(@Param("skillId") UUID skillId,
                    @Param("subjectType") String subjectType,
                    @Param("subjectId") UUID subjectId,
                    @Param("scopeType") String scopeType,
                    @Param("scopeId") UUID scopeId);
    List<SkillBinding> findBySkillIdOrderByCreatedAtAsc(UUID skillId);
    List<SkillBinding> findBySubjectTypeAndSubjectIdOrderByCreatedAtAsc(String subjectType,
                                                                       UUID subjectId);
    @Query("select b, s from SkillBinding b join Skill s on s.id = b.skillId "
            + "where ((b.subjectType = 'agent_principal' and b.subjectId = :principalId) "
            + "    or (b.subjectType = 'user' and b.subjectId = :userId)) "
            + "  and (b.scopeType = 'instance' or b.scopeId = :workspaceId) "
            + "  and s.definitionScopeType <> 'user' "
            + "  and (s.definitionScopeType = 'instance' or s.definitionScopeId = :workspaceId) "
            + "order by case b.subjectType when 'agent_principal' then 0 else 1 end, "
            + "         case b.scopeType when 'workspace' then 0 else 1 end, "
            + "         s.name, s.id")
    List<Object[]> findResolvable(@Param("principalId") UUID principalId,
                                  @Param("userId") UUID userId,
                                  @Param("workspaceId") UUID workspaceId);
}
