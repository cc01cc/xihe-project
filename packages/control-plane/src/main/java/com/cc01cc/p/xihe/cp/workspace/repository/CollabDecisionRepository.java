package com.cc01cc.p.xihe.cp.workspace.repository;

import com.cc01cc.p.xihe.cp.workspace.entity.CollabDecision;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * task-1652: decisions are workspace-scoped. List reads load the workspace's rows because the
 * derived `superseded` state needs the full set of effective `replaces[]` edges; visibility is then
 * applied by the service with the same predicate as reverse-ref lookup.
 */
public interface CollabDecisionRepository extends JpaRepository<CollabDecision, UUID> {

    List<CollabDecision> findByWorkspaceIdOrderByCreatedAtDescIdDesc(UUID workspaceId);

    Optional<CollabDecision> findByIdAndWorkspaceId(UUID id, UUID workspaceId);
}
