package com.cc01cc.p.xihe.cp.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import com.cc01cc.p.xihe.cp.config.entity.ConfigAuditEntity;
import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.config.repository.ConfigAuditRepository;

@Component
public class ConfigAuditWriter {
    @Autowired
    private ConfigAuditRepository auditRepo;
    public List<ConfigAuditEntity> getAuditLogByConfigId(String configId) {
        return auditRepo.findByConfigIdOrderByChangedAtDesc(configId);
    }
    public List<ConfigAuditEntity> getAuditLogByConfigId(String configId, int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        return auditRepo.findByConfigIdOrderByChangedAtDesc(configId,
                org.springframework.data.domain.PageRequest.of(0, bounded));
    }
    public void createAudit(ConfigEntity entity, String oldValue,
            String newValue, String changedBy) {
        createAudit(entity, oldValue, newValue, changedBy, null);
    }
    public void createAudit(ConfigEntity entity, String oldValue,
                            String newValue, String changedBy, String atomSource) {
        ConfigAuditEntity audit = new ConfigAuditEntity();
        audit.setConfigId(entity.getId().toString());
        audit.setLayer(entity.getLayer());
        audit.setDomain(entity.getDomain());
        audit.setConfigKey(entity.getConfigKey());
        audit.setOldValue(auditValue(entity, oldValue));
        audit.setNewValue(auditValue(entity, newValue));
        audit.setChangedBy(changedBy);
        audit.setAtomSource(atomSource);
        auditRepo.save(audit);
    }
    private String auditValue(ConfigEntity entity, String value) {
        if ("context-templates".equals(entity.getDomain())
                || (ConfigPolicy.MODEL_CONFIG_DOMAIN.equals(entity.getDomain())
                    && ConfigPolicy.TEMPLATE_KEYS.contains(entity.getConfigKey()))) {
            if (value == null || value.isBlank()) {
                return "missing";
            }
            return "present:" + sha256(value);
        }
        if (!"model-config".equals(entity.getDomain())
                || !ConfigPolicy.isProviderSecretKey(entity.getConfigKey())) {
            return value;
        }
        if (value == null || value.isBlank()) {
            return "missing";
        }
        return "present:" + sha256(value);
    }
    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
