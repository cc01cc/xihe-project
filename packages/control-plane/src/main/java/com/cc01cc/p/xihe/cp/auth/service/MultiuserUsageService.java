package com.cc01cc.p.xihe.cp.auth.service;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * MULTIUSER-001: authoritative multiuser usage reads and the guard used by hard quotas.
 *
 * <p>The numbers come straight from the tables that already own them — users, workspace
 * {@code WS_OWNER}/{@code WS_EDITOR}/{@code WS_VIEWER} bindings, sessions, files+blob_objects and
 * harness attachment links. There is no {@code principal_usage} record: a second truth would be the
 * next place where a delete or a failed upload leaves a wrong number behind.</p>
 *
 * <p>Defaults are {@code 0 = unlimited}. ConfigService resolves the instance domain; every read is
 * an observable value, and only hard quotas (value > 0) refuse. The refusal path locks the target
 * users row first, so two concurrent creates cannot both pass the same count.</p>
 */
@Service
public class MultiuserUsageService {

    public static final String DOMAIN = "multiuser-policy";
    public static final String MAX_USERS = "maxUsers";
    public static final String MAX_WORKSPACES = "maxWorkspacesPerUser";
    public static final String MAX_ACTIVE_SESSIONS = "maxActiveSessionsPerUser";
    public static final String MAX_BLOB_BYTES = "maxBlobBytesPerUser";
    public static final String MAX_HARNESS_BYTES = "maxHarnessImportBytesPerUser";
    /** Every usage value is a direct aggregate of the owning tables, never a cached record. */
    public static final String SOURCE = "authoritative";

    private final ConfigService config;
    private final UserRepository users;
    private final InstanceOwnerRepository owners;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    @org.springframework.beans.factory.annotation.Autowired
    public MultiuserUsageService(ConfigService config, UserRepository users,
                                 InstanceOwnerRepository owners, JdbcTemplate jdbc,
                                 PlatformTransactionManager transactionManager) {
        this(config, users, owners, jdbc, new TransactionTemplate(transactionManager));
    }

    MultiuserUsageService(ConfigService config, UserRepository users,
                          InstanceOwnerRepository owners, JdbcTemplate jdbc,
                          TransactionTemplate transactions) {
        this.config = config;
        this.users = users;
        this.owners = owners;
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    /**
     * One principal's usage plus the configured limits. Only authoritative counters are returned;
     * a caller never has to combine a snapshot with a cached one.
     */
    public record Usage(UUID principalId, long workspaces, long activeSessions, long blobBytes,
                        long harnessImportBytes, String source, Limits limits) {
    }

    /** The policy values as configured; {@code 0} means unlimited. */
    public record Limits(long maxUsers, long maxWorkspacesPerUser, long maxActiveSessionsPerUser,
                         long maxBlobBytesPerUser, long maxHarnessImportBytesPerUser) {
    }

    /** Instance-level overview for {@code GET /api/v1/instance/user-usage}. */
    public record InstanceUsage(long users, String source, Limits limits) {
    }

    @Transactional(readOnly = true)
    public Limits limits() {
        return new Limits(
                longValue(MAX_USERS),
                longValue(MAX_WORKSPACES),
                longValue(MAX_ACTIVE_SESSIONS),
                longValue(MAX_BLOB_BYTES),
                longValue(MAX_HARNESS_BYTES));
    }

    @Transactional(readOnly = true)
    public InstanceUsage instanceUsage() {
        long activeUsers = countRows(
                "SELECT count(*) FROM users WHERE deleted_at IS NULL AND status = 'ACTIVE'");
        return new InstanceUsage(activeUsers, SOURCE, limits());
    }

    @Transactional(readOnly = true)
    public Usage usageFor(UUID principalId) {
        if (principalId == null) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "A principal is required");
        }
        long workspaces = countRows(
                "SELECT count(DISTINCT b.scope_id) FROM grant_preset_bindings b"
                        + " JOIN grant_presets r ON r.id = b.role_id"
                        + " JOIN workspaces w ON w.id = b.scope_id"
                        + " WHERE b.subject_type = 'user' AND b.subject_id = ?"
                        + " AND b.scope_type = 'workspace'"
                        + " AND r.name IN ('WS_OWNER','WS_EDITOR','WS_VIEWER')"
                        + " AND w.deleted_at IS NULL",
                principalId);
        long sessions = countRows(
                "SELECT count(*) FROM sessions WHERE user_id = ? AND archived = false",
                principalId);
        long blobBytes = blobBytes(principalId);
        long harnessBytes = harnessImportBytes(principalId);
        return new Usage(principalId, workspaces, sessions, blobBytes, harnessBytes, SOURCE, limits());
    }

    /**
     * Hard gate for the account-create doors. {@code 0} (or no row) means unlimited; otherwise
     * the active-user count is checked against the configured cap.
     */
    @Transactional
    public void requireUserCreateAllowed() {
        Limits limits = limits();
        if (limits.maxUsers() <= 0) {
            return;
        }
        // The instance-owner singleton is the same instance mutex the lifecycle writer takes.
        // It makes the count-then-create sequence serialize even when no target user row exists.
        owners.lockSingleton();
        long current = countRows(
                "SELECT count(*) FROM users WHERE deleted_at IS NULL AND status = 'ACTIVE'");
        if (current >= limits.maxUsers()) {
            throw quotaExceeded("maxUsers", current, limits.maxUsers());
        }
    }

    /**
     * Hard gate for a workspace create by one owner. Callers already hold the workspace row lock
     * where relevant; this additionally locks the owner row so two concurrent creates cannot
     * both observe {@code current == limit - 1}.
     */
    public void requireWorkspaceCreateAllowed(UUID ownerUserId) {
        Limits limits = limits();
        if (limits.maxWorkspacesPerUser() <= 0) {
            return;
        }
        requireInTransaction(() -> {
            lockUser(ownerUserId);
            long current = countRows(
                    "SELECT count(DISTINCT b.scope_id) FROM grant_preset_bindings b"
                            + " JOIN grant_presets r ON r.id = b.role_id"
                            + " JOIN workspaces w ON w.id = b.scope_id"
                            + " WHERE b.subject_type = 'user' AND b.subject_id = ?"
                            + " AND b.scope_type = 'workspace'"
                            + " AND r.name IN ('WS_OWNER','WS_EDITOR','WS_VIEWER')"
                            + " AND w.deleted_at IS NULL",
                    ownerUserId);
            if (current >= limits.maxWorkspacesPerUser()) {
                throw quotaExceeded("maxWorkspacesPerUser", current,
                        limits.maxWorkspacesPerUser());
            }
        });
    }

    /**
     * Hard gate for session creation. The session owner row is locked first; the count is
     * {@code archived = false}, the same active-session definition the member and read faces use.
     */
    public void requireSessionCreateAllowed(UUID ownerUserId) {
        Limits limits = limits();
        if (limits.maxActiveSessionsPerUser() <= 0) {
            return;
        }
        requireInTransaction(() -> {
            lockUser(ownerUserId);
            long current = countRows(
                    "SELECT count(*) FROM sessions WHERE user_id = ? AND archived = false",
                    ownerUserId);
            if (current >= limits.maxActiveSessionsPerUser()) {
                throw quotaExceeded("maxActiveSessionsPerUser", current,
                        limits.maxActiveSessionsPerUser());
            }
        });
    }

    /**
     * Hard gate for an attachment upload. The size is the declared/committed byte count; the
     * owner row is locked first so concurrent uploads serialize through the same lock the
     * lifecycle writer uses.
     */
    public void requireBlobBytesAllowed(UUID ownerUserId, long additionalBytes) {
        withBlobBytesAllowed(ownerUserId, additionalBytes, () -> null);
    }

    /**
     * The attachment path must run the insert inside this callback. The user-row lock is then
     * held until the surrounding transaction commits, so a check made here cannot be overtaken by
     * a concurrent upload that inserts before this transaction ends.
     */
    public <T> T withBlobBytesAllowed(UUID ownerUserId, long additionalBytes, Supplier<T> action) {
        Limits limits = limits();
        if (limits.maxBlobBytesPerUser() <= 0) {
            return action.get();
        }
        return transactions.execute(status -> {
            lockUser(ownerUserId);
            long current = blobBytes(ownerUserId);
            requireWithinLimit("maxBlobBytesPerUser", current, additionalBytes,
                    limits.maxBlobBytesPerUser());
            return action.get();
        });
    }

    public void requireHarnessImportBytesAllowed(UUID ownerUserId, long additionalBytes) {
        Limits limits = limits();
        if (limits.maxHarnessImportBytesPerUser() <= 0) {
            return;
        }
        requireInTransaction(() -> {
            lockUser(ownerUserId);
            long current = harnessImportBytes(ownerUserId);
            long requested = Math.max(0, additionalBytes);
            if (requested > limits.maxHarnessImportBytesPerUser()
                    || current > limits.maxHarnessImportBytesPerUser() - requested) {
                throw quotaExceeded("maxHarnessImportBytesPerUser", current,
                        limits.maxHarnessImportBytesPerUser());
            }
        });
    }

    private long blobBytes(UUID ownerUserId) {
        return countRows(
                "SELECT coalesce(sum(b.size_bytes), 0) FROM files f"
                        + " JOIN blob_objects b ON b.id = f.blob_id"
                        + " WHERE f.owner_user_id = ? AND f.status = 'active'",
                ownerUserId);
    }

    private static void requireWithinLimit(String metric, long current, long additionalBytes,
                                           long limit) {
        long requested = Math.max(0, additionalBytes);
        if (requested > limit || current > limit - requested) {
            throw quotaExceeded(metric, current, limit);
        }
    }

    private void requireInTransaction(Runnable check) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive()) {
            check.run();
            return;
        }
        transactions.executeWithoutResult(status -> check.run());
    }

    private void lockUser(UUID userId) {
        User user = users.findByIdForUpdate(userId).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found"));
        if (!user.isUsable()) {
            throw new CpApiException(HttpStatus.CONFLICT, "USER_DISABLED",
                    "A disabled or deleted account cannot consume resources");
        }
    }

    private long longValue(String key) {
        String raw = config.resolve(DOMAIN, key, null, null);
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Long.parseLong(raw.trim()));
        } catch (NumberFormatException malformed) {
            return 0;
        }
    }

    private long harnessImportBytes(UUID ownerUserId) {
        return countRows(
                "SELECT coalesce(sum(l.size_bytes), 0) FROM harness_attachment_links l"
                        + " JOIN harness_events e ON e.id = l.harness_event_id"
                        + " JOIN harness_sessions s ON s.id = e.session_id"
                        + " WHERE s.owner_user_id = ? AND l.status = 'materialized'",
                ownerUserId);
    }

    private long countRows(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    private static CpApiException quotaExceeded(String metric, long used, long limit) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("metric", metric);
        extra.put("used", used);
        extra.put("limit", limit);
        return new CpApiException(HttpStatus.CONFLICT, "PRINCIPAL_QUOTA_EXCEEDED",
                "Principal quota exceeded: " + metric).withExtra(extra);
    }
}
