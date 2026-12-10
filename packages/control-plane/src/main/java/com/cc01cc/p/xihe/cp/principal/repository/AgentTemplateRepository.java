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

/**
 * task-1914: one row per template. Reads are explicitly scoped: a caller never gets a merged
 * cross-layer view from this repository, which is what keeps the old "template id appears in two
 * layers" ambiguity from returning through a query.
 */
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

    /**
     * task-1926: version writes lock the live row before reading max(version), so two editors of
     * the same template cannot both publish `version + 1`. A different template name is unaffected
     * because the lock is on the row being edited, not on the whole table.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from AgentTemplate t where t.id = :id")
    Optional<AgentTemplate> findByIdForUpdate(@Param("id") UUID id);

    /** Newest active version of one template name in one scope; `save-as-template` uses this. */
    @Query("select t from AgentTemplate t where t.scope = :scope"
            + " and ((:scopeId is null and t.scopeId is null) or t.scopeId = :scopeId)"
            + " and t.name = :name and t.status = 'active'"
            + " order by t.version desc")
    List<AgentTemplate> findActiveVersions(@Param("scope") String scope,
                                           @Param("scopeId") UUID scopeId,
                                           @Param("name") String name);

    /** `save-as-template` must not silently overwrite a live version; it bumps to max+1. */
    @Query("select coalesce(max(t.version), 0) from AgentTemplate t where t.scope = :scope"
            + " and ((:scopeId is null and t.scopeId is null) or t.scopeId = :scopeId)"
            + " and t.name = :name")
    int maxVersion(@Param("scope") String scope, @Param("scopeId") UUID scopeId,
                   @Param("name") String name);

    /**
     * task-1926: every version row with this name in this scope, newest first. The version history
     * read face uses it; the old name is not unique on its own, so scope + name is the key.
     */
    @Query("select t from AgentTemplate t where t.scope = :scope"
            + " and ((:scopeId is null and t.scopeId is null) or t.scopeId = :scopeId)"
            + " and t.name = :name"
            + " order by t.version desc")
    List<AgentTemplate> findVersions(@Param("scope") String scope,
                                     @Param("scopeId") UUID scopeId,
                                     @Param("name") String name);
}
