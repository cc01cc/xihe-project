package com.cc01cc.p.xihe.cp.context.repository;

import com.cc01cc.p.xihe.cp.context.entity.ContextSourceHash;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface ContextSourceHashRepository extends JpaRepository<ContextSourceHash, UUID> {

    Optional<ContextSourceHash> findByWorkspaceIdAndSourceKey(String workspaceId, String sourceKey);

    /**
     * task-2090: workspace-scoped rows from the old single-root contract are rebuildable cache and
     * must not be reused for every declared root. New rows use the root-scoped source key.
     */
    @Transactional
    long deleteByWorkspaceIdAndSourceKey(String workspaceId, String sourceKey);
}
