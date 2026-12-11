package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Locale;
import java.util.Optional;

/**
 * Gives a newly registered account a lightweight personal workspace when it has none.
 *
 * <p>The workspace has no roots and no host path, so it is created as
 * {@code managed_import + docker}. That is the only legal no-root shape today and, unlike
 * {@code direct_attach}, it performs no Runtime capability probe. The create still uses the
 * normal {@link WorkspaceService#createWorkspace} entry point, which binds the caller as
 * {@code WS_OWNER} and records the per-user idempotency key.</p>
 *
 * <p>The first-run admin keeps the workspace owned by {@code FirstRunContentSeeder}: when content
 * seeding is enabled and the caller is the current instance owner, this provisioner deliberately
 * does nothing so the seed remains the single first-run workspace path.</p>
 *
 * <p>The create runs right after the registration transaction commits, in its own transaction.
 * That ordering is required by the schema: the {@code WS_OWNER} binding's {@code granted_by} is a
 * foreign key to the new user, so the user row must be visible to the workspace transaction. The
 * JPA provider exposes no savepoint support, so keeping both writes in one transaction while also
 * allowing a workspace failure to leave registration committed is not possible.</p>
 *
 * <p>Failure is soft: any create failure is rolled back in the workspace transaction, logged, and
 * returned as empty, so registration still succeeds with {@code workspaceId = null}.</p>
 */
@Component
public class RegistrationWorkspaceProvisioner {

    private static final Logger logger =
            LoggerFactory.getLogger(RegistrationWorkspaceProvisioner.class);

    static final String WORKSPACE_NAME = "Default workspace";
    static final String WORKSPACE_DESCRIPTION =
            "Lightweight personal workspace created for this account.";
    static final String IDEMPOTENCY_KEY_PREFIX = "register-default-workspace:";
    static final String STORAGE_MODE = "managed_import";
    static final String EXECUTION_MODE = "docker";
    static final String SEED_CONTENT_DISABLED = "false";

    private final WorkspaceService workspaceService;
    private final InstanceOwnershipService instanceOwnership;
    private final TransactionTemplate workspaceTransaction;
    private final boolean contentSeedingEnabled;

    public RegistrationWorkspaceProvisioner(
            WorkspaceService workspaceService,
            InstanceOwnershipService instanceOwnership,
            PlatformTransactionManager transactionManager,
            @Value("${cp.bootstrap.seed-content:auto}") String seedContent) {
        this.workspaceService = workspaceService;
        this.instanceOwnership = instanceOwnership;
        this.workspaceTransaction = new TransactionTemplate(transactionManager);
        this.workspaceTransaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.contentSeedingEnabled = !SEED_CONTENT_DISABLED.equals(
                seedContent == null ? "" : seedContent.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Returns the caller's existing active workspace, a newly created lightweight one, or empty
     * when this registration must stay without a workspace (first-run seed path or fail-soft).
     */
    public Optional<Workspace> provision(User user) {
        if (user == null || user.getId() == null) {
            return Optional.empty();
        }
        String userId = user.getId().toString();
        try {
            Optional<Workspace> existing = workspaceService.firstActiveWorkspace(userId);
            if (existing.isPresent()) {
                return existing;
            }
            if (contentSeedingEnabled && instanceOwnership.isCurrentOwner(userId)) {
                // First-run content seeding owns the first account's workspace. Keeping it out of
                // this path avoids creating a second workspace before the seed trigger runs.
                return Optional.empty();
            }
            Workspace workspace = workspaceTransaction.execute(status -> createWorkspaceNow(userId));
            return Optional.ofNullable(workspace);
        } catch (RuntimeException failure) {
            String code = failure instanceof CpApiException cp ? cp.getCode() : failure.getClass().getSimpleName();
            logger.warn("Registration default workspace skipped: userId={} code={}", userId, code);
            return Optional.empty();
        }
    }

    private Workspace createWorkspaceNow(String userId) {
        return workspaceService.createWorkspace(
                WORKSPACE_NAME,
                WORKSPACE_DESCRIPTION,
                userId,
                null,
                null,
                STORAGE_MODE,
                null,
                EXECUTION_MODE,
                IDEMPOTENCY_KEY_PREFIX + userId);
    }
}
