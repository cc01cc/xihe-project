package com.cc01cc.p.xihe.cp.plugin;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PluginBindingRepository extends JpaRepository<PluginBinding, UUID> {
    List<PluginBinding> findByWorkspaceIdOrderByCreatedAtAsc(UUID workspaceId);
    List<PluginBinding> findByWorkspaceIdAndStateOrderByCreatedAtAsc(UUID workspaceId, String state);
    Optional<PluginBinding> findByIdAndWorkspaceId(UUID id, UUID workspaceId);
    Optional<PluginBinding> findByWorkspaceIdAndPluginId(UUID workspaceId, String pluginId);
    long countByPluginId(String pluginId);
}
