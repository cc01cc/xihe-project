package com.cc01cc.p.xihe.cp.repository;

import com.cc01cc.p.xihe.cp.entity.TerminalSandbox;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TerminalSandboxRepository extends JpaRepository<TerminalSandbox, UUID> {

    Optional<TerminalSandbox> findByTerminalId(String terminalId);

    List<TerminalSandbox> findByRunIdAndStatus(UUID runId, String status);

    List<TerminalSandbox> findByWorkspaceIdAndStatus(UUID workspaceId, String status);
}
