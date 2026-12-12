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
 * Durable config audit trail: the allow-side record of every accepted config write.
 *
 * <p>Reads are bounded by design — callers ask for the most recent N rows of one config, never for
 * a walk of the whole table. Contract in {@code spec/security/audit.md}.
 */
@Component
public class ConfigAuditWriter {

    @Autowired
    private ConfigAuditRepository auditRepo;

    public List<ConfigAuditEntity> getAuditLogByConfigId(String configId) {
        return auditRepo.findByConfigIdOrderByChangedAtDesc(configId);
    }

    /**
     * One config's most recent N rows, with N clamped to 1..200. The bound is part of the contract:
     * an unbounded read of this table is what turns an append-only audit log into a scan.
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
     * The allow-side record: grant source, actor, and a before/after digest.
     *
     * <p>Four deliberate choices (not defaults — read them before editing this method):</p>
     * <ol>
     *   <li><b>Same transaction as the write.</b> Called inside the caller's transaction, so an
     *       audit failure rolls the business write back: a config write never commits without its row.</li>
     *   <li><b>No swallow-and-continue.</b> Never wrap this in a {@code try/catch} that logs and
     *       returns — that is how a gate stays green after its guarantee is gone.</li>
     *   <li><b>"Audit must not block the write" is a contract change</b>, not a tuning knob: it has
     *       to arrive with an observable signal (WARN + counter/event) and be marked deliberate here.</li>
     *   <li><b>The rejection side is not stored here</b> (see {@code spec/security/audit.md}):
     *       refused writes stay on the WARN/JSONL channel, so this table only holds accepted writes.</li>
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
