package com.cc01cc.p.xihe.cp.principal.repository;

import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplate;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AgentTemplateRepository extends JpaRepository<AgentTemplate, UUID> {
    List<AgentTemplate> findByScopeAndScopeIdIsNullOrderByCreatedAtAsc(String scope);
    List<AgentTemplate> findByScopeAndScopeIdOrderByCreatedAtAsc(String scope, UUID scopeId);
    List<AgentTemplate> findByScopeAndScopeIdIsNullAndStatusOrderByCreatedAtAsc(
            String scope, String status);
    List<AgentTemplate> findByScopeAndScopeIdAndStatusOrderByCreatedAtAsc(
            String scope, UUID scopeId, String status);
    Optional<AgentTemplate> findByScopeAndScopeIdIsNullAndId(String scope, UUID id);
    Optional<AgentTemplate> findByScopeAndScopeIdAndId(String scope, UUID scopeId, UUID id);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from AgentTemplate t where t.id = :id")
    Optional<AgentTemplate> findByIdForUpdate(@Param("id") UUID id);
    @Query("select t from AgentTemplate t where t.scope = :scope"
            + " and ((:scopeId is null and t.scopeId is null) or t.scopeId = :scopeId)"
            + " and t.name = :name and t.status = 'active'"
            + " order by t.version desc")
    List<AgentTemplate> findActiveVersions(@Param("scope") String scope,
                                           @Param("scopeId") UUID scopeId,
                                           @Param("name") String name);
    @Query("select coalesce(max(t.version), 0) from AgentTemplate t where t.scope = :scope"
            + " and ((:scopeId is null and t.scopeId is null) or t.scopeId = :scopeId)"
            + " and t.name = :name")
    int maxVersion(@Param("scope") String scope, @Param("scopeId") UUID scopeId,
                   @Param("name") String name);
    @Query("select t from AgentTemplate t where t.scope = :scope"
            + " and ((:scopeId is null and t.scopeId is null) or t.scopeId = :scopeId)"
            + " and t.name = :name"
            + " order by t.version desc")
    List<AgentTemplate> findVersions(@Param("scope") String scope,
                                     @Param("scopeId") UUID scopeId,
                                     @Param("name") String name);
}
