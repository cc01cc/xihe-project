package com.cc01cc.p.xihe.cp.workspace.repository;

import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRoot;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface WorkspaceRootRepository extends JpaRepository<WorkspaceRoot, UUID> {
    List<WorkspaceRoot> findByWorkspaceIdAndDeletedAtIsNullOrderByPositionAsc(UUID workspaceId);
    Optional<WorkspaceRoot> findByIdAndDeletedAtIsNull(UUID id);
}
