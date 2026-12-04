package com.cc01cc.p.xihe.cp.policy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ToolSettingRepository extends JpaRepository<ToolSettingEntity, ToolSettingEntity.Key> {

    List<ToolSettingEntity> findByIdToolIdOrderByIdLayerAsc(String toolId);
}
