package com.cc01cc.p.xihe.cp.mcp;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.UUID;

public interface WorkspaceMcpDisabledRepository extends JpaRepository<WorkspaceMcpDisabled, UUID> {
    List<WorkspaceMcpDisabled> findByWorkspaceIdOrderByServerNameAsc(UUID workspaceId);
    void deleteByWorkspaceId(UUID workspaceId);
}
