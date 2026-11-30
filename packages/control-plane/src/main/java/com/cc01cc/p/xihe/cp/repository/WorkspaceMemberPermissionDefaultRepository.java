package com.cc01cc.p.xihe.cp.repository;

import com.cc01cc.p.xihe.cp.entity.WorkspaceMemberPermissionDefault;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface WorkspaceMemberPermissionDefaultRepository
        extends JpaRepository<WorkspaceMemberPermissionDefault, UUID> {

    Optional<WorkspaceMemberPermissionDefault> findByWorkspaceIdAndPrincipalKindAndPrincipalId(
            UUID workspaceId, String principalKind, UUID principalId);
}
