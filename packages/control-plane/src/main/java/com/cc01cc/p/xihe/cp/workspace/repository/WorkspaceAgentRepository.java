package com.cc01cc.p.xihe.cp.workspace.repository;

import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface WorkspaceAgentRepository extends JpaRepository<WorkspaceAgent, WorkspaceAgentId> {
    List<WorkspaceAgent> findByIdWorkspaceId(UUID workspaceId);

    List<WorkspaceAgent> findByIdPrincipalId(UUID principalId);

    /**
     * task-1373: the per-workspace default-agent flag and its partial unique index are gone (dropped
     * by V193). A workspace no longer answers "which one agent" with a single row — the session
     * default chain reads participants, not a binding flag.
     */
}
