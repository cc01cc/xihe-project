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
    public void record(String sessionId, String toolName, String action, String detail,
                       String workspaceId) {
        record(sessionId, toolName, action, detail, workspaceId, TenantContext.getUserId());
    }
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
    static String sanitize(String detail) {
        if (detail == null) {
            return null;
        }
        String tokenSafe = CredentialTokenFormat.redact(detail);
        String bearerSafe = BEARER.matcher(tokenSafe).replaceAll("$1***redacted***");
        return SENSITIVE_ASSIGNMENT.matcher(bearerSafe).replaceAll("$1$2***redacted***");
    }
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
            logger.error("Failed to persist auth audit action={} requestId={}",
                    action, safeRequestId, e);
        }
    }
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
    public UUID recordDurableChange(String actorUserId, String workspaceId, String action,
            String resourceType, String resourceId, String detail) {
        return recordDurableChange(actorUserId, workspaceId, action, resourceType, resourceId,
                detail, null);
    }
    public UUID recordDurableChange(String actorUserId, String workspaceId, String action,
            String resourceType, String resourceId, String detail, UUID onBehalfOfUserId) {
        return recordDurableChange(actorUserId, workspaceId, action, resourceType, resourceId,
                detail, onBehalfOfUserId, workspaceId == null ? "unattributed" : "workspace");
    }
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
