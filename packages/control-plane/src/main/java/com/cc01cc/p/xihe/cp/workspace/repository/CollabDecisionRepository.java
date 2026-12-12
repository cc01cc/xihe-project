package com.cc01cc.p.xihe.cp.workspace.repository;

import com.cc01cc.p.xihe.cp.workspace.entity.CollabDecision;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CollabDecisionRepository extends JpaRepository<CollabDecision, UUID> {
    List<CollabDecision> findByWorkspaceIdOrderByCreatedAtDescIdDesc(UUID workspaceId);
    Optional<CollabDecision> findByIdAndWorkspaceId(UUID id, UUID workspaceId);
}
