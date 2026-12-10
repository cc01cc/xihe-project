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

/**
 * Config audit read/write cluster formerly embedded in {@link ConfigService}.
 */
@Component
public class ConfigAuditWriter {

    @Autowired
    private ConfigAuditRepository auditRepo;

    public List<ConfigAuditEntity> getAuditLogByConfigId(String configId) {
        return auditRepo.findByConfigIdOrderByChangedAtDesc(configId);
    }

    /**
     * task-309: the ruling's only sanctioned consumer shape — "the most recent N rows for one
     * config". Unbounded reads of this table are exactly what a "no readers" table invites.
     */
    public List<ConfigAuditEntity> getAuditLogByConfigId(String configId, int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        return auditRepo.findByConfigIdOrderByChangedAtDesc(configId,
                org.springframework.data.domain.PageRequest.of(0, bounded));
    }

    public void createAudit(ConfigEntity entity, String oldValue,
            String newValue, String changedBy) {
        createAudit(entity, oldValue, newValue, changedBy, null);
    }

    /**
     * task-309 (user ruling b): the allow-side record — grant source + who + before/after digest.
     *
     * <p>Four deliberate choices (not defaults — read them before editing this method):</p>
     * <ol>
     *   <li><b>Same transaction as the write.</b> Called inside the caller's transaction, so an
     *       audit failure rolls the business write back: a config write never commits without its row.</li>
     *   <li><b>No swallow-and-continue.</b> Never wrap this in a {@code try/catch} that logs and
     *       returns — that is how a gate stays green after its guarantee is gone.</li>
     *   <li><b>If a future ruling wants "audit must not block the write"</b>, it must arrive with an
     *       observable signal (WARN + counter/event) and the choice must be marked deliberate here.</li>
     *   <li><b>The rejection side stays WARN/JSONL</b> ({@code task-248}); it is not moved into this
     *       table by this change.</li>
     * </ol>
     */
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
