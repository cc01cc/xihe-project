package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.audit.entity.AuditLog;
import com.cc01cc.p.xihe.cp.logging.RequestIdFilter;
import com.cc01cc.p.xihe.cp.audit.repository.AuditLogRepository;
import com.cc01cc.p.xihe.cp.util.CredentialTokenFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * AuditLogger records all MCP tool calls and policy decisions.
 * Persists operational audit records to JSONL and durable change records to the
 * existing audit_logs table; also keeps a bounded in-memory recent-records view.
 */
@Component
public class AuditLogger {

    private static final Logger logger = LoggerFactory.getLogger(AuditLogger.class);
    private static final Logger auditLog = LoggerFactory.getLogger("AUDIT");
    private static final int MAX_RECENT_RECORDS = 1000;
    private static final Set<String> DURABLE_AUTH_ACTIONS = Set.of("login_locked", "login_unlocked");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern BEARER = Pattern.compile("(?i)(Bearer\\s+)[^\\s,;]+");
    private static final Pattern SENSITIVE_ASSIGNMENT = Pattern.compile(
        "(?i)(authorization|cookie|access[_-]?token|refresh[_-]?token|api[_-]?key|secret|password|arguments?|raw[_-]?arguments?)"
            + "(\\s*[:=]\\s*)(\\\"(?:\\\\.|[^\\\"])*\\\"|'(?:\\\\.|[^'])*'|\\{[^{}]*\\}|\\[[^\\[\\]]*\\]|[^\\s,;}]+)"
    );

    private final Map<String, AuditRecord> recentRecords = new ConcurrentHashMap<>();
    private final boolean logToConsole;
    private final AuditLogRepository auditLogRepository;

    @Autowired
    public AuditLogger(@Value("${cp.audit.log-to-console:true}") boolean logToConsole,
            AuditLogRepository auditLogRepository) {
        this.logToConsole = logToConsole;
        this.auditLogRepository = auditLogRepository;
    }

    AuditLogger(boolean logToConsole) {
        this(logToConsole, null);
    }

    public void record(String sessionId, String toolName, String action, String detail) {
        record(sessionId, toolName, action, detail,
                TenantContext.getWorkspaceId(), TenantContext.getUserId());
    }

    /**
     * PLAN-0559: workspace-scoped callers may pass the workspace explicitly.
     */
    public void record(String sessionId, String toolName, String action, String detail,
                       String workspaceId) {
        record(sessionId, toolName, action, detail, workspaceId, TenantContext.getUserId());
    }

    /**
     * PLAN-0559: keep the workspace and actor dimensions on the JSONL
     * tool/policy audit trail. The durable audit_logs rows already carry
     * workspace_id/user_id; this overload covers the file appender without
     * changing the DB schema.
     */
    public void record(String sessionId, String toolName, String action, String detail,
                       String workspaceId, String actorId) {
        String safeDetail = sanitize(detail);
        AuditRecord record = new AuditRecord(
            sessionId,
            toolName,
            action,
            safeDetail,
            Instant.now()
        );
        if (recentRecords.size() >= MAX_RECENT_RECORDS) {
            recentRecords.keySet().stream().findAny().ifPresent(recentRecords::remove);
        }
        recentRecords.put(sessionId + ":" + toolName + ":" + action, record);

        String truncatedDetail = safeDetail != null && safeDetail.length() > 100
            ? safeDetail.substring(0, 100) + "..."
            : safeDetail;
        // Persistent audit trail (file appender, survives restarts)
        auditLog.info(
            "workspace={} | actor={} | session={} | tool={} | action={} | detail={}",
            workspaceId == null ? "unknown" : workspaceId,
            actorId == null ? "unknown" : actorId,
            sessionId,
            toolName,
            action,
            truncatedDetail
        );

        if (logToConsole) {
            logger.info(
                "[AUDIT] {} | session={} | tool={} | action={} | detail={}",
                record.timestamp(),
                sessionId,
                toolName,
                action,
                truncatedDetail
            );
        }
    }

    public Map<String, AuditRecord> getRecentRecords() {
        return recentRecords;
    }

    /** Redacts credentials and raw request material before memory or log serialization. */
    static String sanitize(String detail) {
        if (detail == null) {
            return null;
        }
        String tokenSafe = CredentialTokenFormat.redact(detail);
        String bearerSafe = BEARER.matcher(tokenSafe).replaceAll("$1***redacted***");
        return SENSITIVE_ASSIGNMENT.matcher(bearerSafe).replaceAll("$1$2***redacted***");
    }

    /**
     * PLAN-0307 T2.25: management-plane config export audit. Records actor,
     * time (logger timestamp), whether secrets were included and how many
     * connections were carried — never the response body or key material.
     */
    public void recordConfigExport(String actor, String layer, boolean includeSecrets, long connectionCount) {
        auditLog.info(
            "action=config_export | actor={} | layer={} | includeSecrets={} | connections={}",
            actor,
            layer,
            includeSecrets,
            connectionCount
        );
        if (logToConsole) {
            logger.info(
                "[AUDIT] action=config_export | actor={} | layer={} | includeSecrets={} | connections={}",
                actor,
                layer,
                includeSecrets,
                connectionCount
            );
        }
    }

    /**
     * PLAN-0495 T2.2 (contract: 0494 I1 + 0495 §方案 5): credential manage
     * actions (credential_created / _replaced / _deleted / _rotated). Detail
     * carries id, owner, kind, tier and fingerprint only — the plaintext value
     * and its suffix never enter any audit sink.
     */
    public void recordCredentialEvent(String actor, String action, String credentialId,
            String ownerType, String ownerId, String kind, String deliveryTier, String fingerprint) {
        auditLog.info(
            "action={} | actor={} | credential={} | owner={}/{} | kind={} | tier={} | fingerprint={}",
            action,
            actor,
            credentialId,
            ownerType,
            ownerId,
            kind,
            deliveryTier,
            fingerprint
        );
        if (logToConsole) {
            logger.info(
                "[AUDIT] action={} | actor={} | credential={} | owner={}/{} | kind={} | tier={} | fingerprint={}",
                action,
                actor,
                credentialId,
                ownerType,
                ownerId,
                kind,
                deliveryTier,
                fingerprint
            );
        }
    }

    /**
     * PLAN-0495 M3 (0495 §方案 3): credential rotation batch audit — counts and
     * results only, never a value or ciphertext.
     */
    public void recordCredentialRotation(String actor, int migrated, int conflicts, int failures,
            long remaining, String targetVersion) {
        auditLog.info(
            "action=credential_rotated | actor={} | migrated={} | conflicts={} | failures={} | remaining={} | targetVersion={}",
            actor,
            migrated,
            conflicts,
            failures,
            remaining,
            targetVersion
        );
        if (logToConsole) {
            logger.info(
                "[AUDIT] action=credential_rotated | actor={} | migrated={} | conflicts={} | failures={} | remaining={} | targetVersion={}",
                actor,
                migrated,
                conflicts,
                failures,
                remaining,
                targetVersion
            );
        }
    }

    /**
     * PLAN-0558: authentication audit. Every counted failure is written to the
     * AUDIT JSONL stream; only lock/unlock transitions are persisted to
     * audit_logs so an unauthenticated attacker cannot fill the DB pool.
     * Callers must pass already-masked email/IP; no credential material is allowed.
     */
    public void recordAuthEvent(String action, String maskedEmail, String ip, String requestId,
            String reason, String userId) {
        String safeRequestId = requestId != null && REQUEST_ID.matcher(requestId).matches()
                ? requestId : "invalid";
        String detail = "email=" + safeAuditValue(maskedEmail)
                + " ip=" + safeAuditValue(ip)
                + " reason=" + safeAuditValue(reason)
                + " requestId=" + safeRequestId;
        auditLog.info("action={} | actor={} | resourceType=auth | detail={}",
                action, userId, detail);
        if (logToConsole) {
            logger.info("[AUDIT] action={} | actor={} | resourceType=auth | detail={}",
                    action, userId, detail);
        }
        if (!DURABLE_AUTH_ACTIONS.contains(action)) {
            return;
        }
        if (auditLogRepository == null) {
            logger.warn("Durable audit repository is not configured; auth action {} kept in JSONL only",
                    action);
            return;
        }
        try {
            AuditLog entry = new AuditLog(action, "auth");
            entry.setUserId(userId);
            entry.setDetails(detail);
            entry.setAuditScope("instance");
            entry.setRequestId(safeRequestIdOrNull(requestId));
            auditLogRepository.save(entry);
        } catch (RuntimeException e) {
            // Auth audit must never turn a login attempt into an outage.
            logger.error("Failed to persist auth audit action={} requestId={}",
                    action, safeRequestId, e);
        }
    }

    /**
     * Durable audit {@code details} is a {@code key=value;} sequence read back with <em>prefix</em>
     * {@code LIKE} filters, so a user-controlled value must never be able to forge a separator
     * ({@code ;}), a key boundary ({@code =}), a wildcard ({@code %}) or a line break — anywhere, not
     * just when an attacker is involved: {@code restored=0} already contains {@code 0}, and a naive
     * {@code LIKE '%failed%'} filter matched a successful {@code result=rolled_back} row on the real
     * stack (task-548 / task-575 share this one rule).
     */
    public static String escapeField(String value) {
        if (value == null || value.isBlank()) {
            return "none";
        }
        return value.replace("%", "%25").replace(";", "%3B").replace("=", "%3D")
                .replace("\r", "%0D").replace("\n", "%0A");
    }

    private static String safeAuditValue(String value) {
        if (value == null) {
            return "unknown";
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return "unknown";
        }
        return trimmed.length() > 200 ? trimmed.substring(0, 200) : trimmed;
    }

    /** Persists sensitive state changes in the existing audit_logs stream. */
    public UUID recordDurableChange(String actorUserId, String workspaceId, String action,
            String resourceType, String resourceId, String detail) {
        return recordDurableChange(actorUserId, workspaceId, action, resourceType, resourceId,
                detail, null);
    }

    /** Persists an Agent action with a separately derived user-data owner. */
    public UUID recordDurableChange(String actorUserId, String workspaceId, String action,
            String resourceType, String resourceId, String detail, UUID onBehalfOfUserId) {
        return recordDurableChange(actorUserId, workspaceId, action, resourceType, resourceId,
                detail, onBehalfOfUserId, workspaceId == null ? "unattributed" : "workspace");
    }

    /** Persists an explicitly instance-scoped state change. */
    public UUID recordInstanceDurableChange(String actorUserId, String action,
            String resourceType, String resourceId, String detail) {
        return recordDurableChange(actorUserId, null, action, resourceType, resourceId,
                detail, null, "instance");
    }

    private UUID recordDurableChange(String actorUserId, String workspaceId, String action,
            String resourceType, String resourceId, String detail, UUID onBehalfOfUserId,
            String auditScope) {
        if (auditLogRepository == null) {
            throw new IllegalStateException("Durable audit repository is not configured");
        }
        String safeDetail = sanitize(detail);
        AuditLog entry = new AuditLog(action, resourceType);
        entry.setUserId(actorUserId);
        entry.setOnBehalfOfUserId(onBehalfOfUserId == null ? null : onBehalfOfUserId.toString());
        entry.setWorkspaceId(workspaceId);
        entry.setAuditScope(auditScope);
        entry.setRequestId(safeRequestIdOrNull(MDC.get(RequestIdFilter.MDC_KEY)));
        entry.setResourceId(resourceId);
        entry.setDetails(safeDetail);
        auditLogRepository.save(entry);
        auditLogRepository.flush();

        Runnable logRecord = () -> {
            auditLog.info(
                    "action={} | actor={} | workspace={} | resourceType={} | resourceId={} | detail={}",
                    action, actorUserId, workspaceId, resourceType, resourceId, safeDetail);
            if (logToConsole) {
                logger.info(
                        "[AUDIT] action={} | actor={} | workspace={} | resourceType={} | resourceId={} | detail={}",
                    action, actorUserId, workspaceId, resourceType, resourceId, safeDetail);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    logRecord.run();
                }
            });
        } else {
            logRecord.run();
        }
        return entry.getId();
    }

    private static String safeRequestIdOrNull(String requestId) {
        return requestId != null && REQUEST_ID.matcher(requestId).matches() ? requestId : null;
    }

    public record AuditRecord(
        String sessionId,
        String toolName,
        String action,
        String detail,
        Instant timestamp
    ) {}
}
