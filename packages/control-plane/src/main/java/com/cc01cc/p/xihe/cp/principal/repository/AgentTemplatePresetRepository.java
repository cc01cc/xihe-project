package com.cc01cc.p.xihe.cp.principal.repository;

import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplatePreset;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** task-1914: preset rows for the template table; scoped exactly like the template. */
@Repository
public interface AgentTemplatePresetRepository extends JpaRepository<AgentTemplatePreset, UUID> {

    Optional<AgentTemplatePreset> findByScopeAndScopeIdIsNullAndPresetId(String scope, UUID presetId);

    Optional<AgentTemplatePreset> findByScopeAndScopeIdAndPresetId(String scope, UUID scopeId, UUID presetId);

    List<AgentTemplatePreset> findByScopeAndScopeIdIsNull(String scope);

    List<AgentTemplatePreset> findByScopeAndScopeId(String scope, UUID scopeId);

}
