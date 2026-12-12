package com.cc01cc.p.xihe.cp.mcp;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface InstanceMcpServerRepository extends JpaRepository<InstanceMcpServer, UUID> {
    List<InstanceMcpServer> findAllByOrderByNameAsc();
    Optional<InstanceMcpServer> findByName(String name);
    boolean existsByName(String name);
}
