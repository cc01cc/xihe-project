package com.cc01cc.p.xihe.cp.mcp;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** task-1493: persistence for the instance-level MCP registry ({@code mcp_instance_servers}). */
public interface InstanceMcpServerRepository extends JpaRepository<InstanceMcpServer, UUID> {

    List<InstanceMcpServer> findAllByOrderByNameAsc();

    Optional<InstanceMcpServer> findByName(String name);

    boolean existsByName(String name);
}
