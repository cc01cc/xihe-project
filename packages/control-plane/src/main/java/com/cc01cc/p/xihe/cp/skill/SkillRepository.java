package com.cc01cc.p.xihe.cp.skill;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface SkillRepository extends JpaRepository<Skill, UUID> {
    @Query("select s from Skill s where s.name = :name and s.definitionScopeType = :scopeType "
            + "and ((:scopeId is null and s.definitionScopeId is null) "
            + "or s.definitionScopeId = :scopeId)")
    Optional<Skill> findQualified(@Param("name") String name,
                                  @Param("scopeType") String scopeType,
                                  @Param("scopeId") UUID scopeId);
    @Query("select s from Skill s where s.name = :name "
            + "and s.definitionScopeType = 'user' and s.definitionScopeUserId = :ownerUserId")
    Optional<Skill> findQualifiedPersonal(@Param("name") String name,
                                          @Param("ownerUserId") UUID ownerUserId);
    @Query("select s from Skill s where s.definitionScopeType = :scopeType "
            + "and ((:scopeId is null and s.definitionScopeId is null) "
            + "or s.definitionScopeId = :scopeId) order by s.name, s.id")
    List<Skill> findByDefinitionScope(@Param("scopeType") String scopeType,
                                      @Param("scopeId") UUID scopeId);
    @Query("select s from Skill s where s.definitionScopeType = 'user' "
            + "and s.definitionScopeUserId = :ownerUserId order by s.name, s.id")
    List<Skill> findByPersonalScope(@Param("ownerUserId") UUID ownerUserId);
}
