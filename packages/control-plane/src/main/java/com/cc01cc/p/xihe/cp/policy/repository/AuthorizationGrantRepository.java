package com.cc01cc.p.xihe.cp.policy.repository;

import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface AuthorizationGrantRepository extends JpaRepository<AuthorizationGrant, UUID> {
    boolean existsBySubjectTypeAndSubjectIdAndSource(String subjectType, UUID subjectId, String source);
    long countBySubjectTypeAndSubjectIdAndSource(String subjectType, UUID subjectId, String source);
    List<AuthorizationGrant> findBySubjectTypeAndSubjectId(String subjectType, UUID subjectId);
    List<AuthorizationGrant> findBySubjectTypeAndSubjectIdIn(String subjectType, List<UUID> subjectIds);
    void deleteBySubjectTypeAndSubjectId(String subjectType, UUID subjectId);
    @Query("select g from AuthorizationGrant g "
            + "where g.subjectType = :subjectType and g.subjectId = :subjectId "
            + "and g.source in :sources "
            + "and (g.scopeType = 'instance' or (g.scopeType = 'workspace' and g.scopeId = :workspaceId))")
    List<AuthorizationGrant> findScopedGrants(@Param("subjectType") String subjectType,
                                              @Param("subjectId") UUID subjectId,
                                              @Param("sources") Collection<String> sources,
                                              @Param("workspaceId") UUID workspaceId);
    List<AuthorizationGrant> findBySubjectTypeAndSubjectIdAndSource(String subjectType, UUID subjectId,
                                                                   String source);
}
