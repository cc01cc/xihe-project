package com.cc01cc.p.xihe.cp.mcp;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/** task-1504: persistence for one workspace's MCP close-list ({@code workspace_mcp_disabled}). */
public interface WorkspaceMcpDisabledRepository extends JpaRepository<WorkspaceMcpDisabled, UUID> {

    List<WorkspaceMcpDisabled> findByWorkspaceIdOrderByServerNameAsc(UUID workspaceId);

    void deleteByWorkspaceId(UUID workspaceId);
}
