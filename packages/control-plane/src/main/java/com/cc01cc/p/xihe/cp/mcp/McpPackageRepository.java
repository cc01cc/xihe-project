package com.cc01cc.p.xihe.cp.mcp;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** task-1676: installed MCP package versions. */
public interface McpPackageRepository extends JpaRepository<McpPackage, UUID> {

    List<McpPackage> findAllByOrderByPackageIdAscInstalledAtDesc();

    List<McpPackage> findByPackageIdOrderByInstalledAtDesc(String packageId);

    Optional<McpPackage> findByPackageIdAndVersion(String packageId, String version);

    Optional<McpPackage> findByPackageIdAndDigest(String packageId, String digest);

    boolean existsByPackageId(String packageId);
}
