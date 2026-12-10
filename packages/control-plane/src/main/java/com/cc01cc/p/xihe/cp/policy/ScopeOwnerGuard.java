package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;

import java.util.Optional;
import java.util.UUID;

/**
 * task-1557: the single evaluation point for "does this scope still keep a usable owner".
 *
 * <p>Three places ask this question. Two are writes that already refuse the change:
 * {@code BindingAdminService#requireScopeKeepsItsOwner} (the full-set {@code PUT} post-state check —
 * {@code 409 LAST_SUPER_ADMIN} at instance scope, {@code 409 LAST_OWNER} at workspace scope) and
 * {@code GrantDefaultService} (the instance-tier handover post-state check). The third is new: the
 * read side has to answer it <b>per binding row</b> so the member detail can disable the checkbox
 * instead of letting the user click and then fail. Three inline copies of one rule drift (the same
 * reasoning as task-1521), so all three call <b>here</b>: one role handle, one count query, one
 * threshold, one problem code per scope.</p>
 *
 * <p>"Usable" is the repository's own query — instance scope (or the given workspace), subject type
 * {@code user}, {@code status = ACTIVE}, {@code deletedAt is null}. A DISABLED or soft-deleted
 * account is not counted, because it can never log in and therefore never rescues the scope. Nothing
 * is cached. The system preset is named through {@link SystemGrantPresetCatalog}, the same handle the
 * write side already uses — this is a capability fact computed server-side from the binding table,
 * not a role-name test a client would have to repeat.</p>
 *
 * <p>Static on purpose: the guard is a pure read over two repositories, so the write side keeps its
 * existing collaborators and the read side inherits the same transaction boundary as the view it
 * feeds. Adding a bean here would have meant widening a constructor whose call sites live outside
 * this card's write scope.</p>
 */
public final class ScopeOwnerGuard {

    /** I5: the scope must keep at least this many usable owner bindings. */
    private static final long MINIMUM_USABLE_HOLDERS = 1;

    /** The problem code the instance-scope write answers with when the guard fails. */
    public static final String LAST_SUPER_ADMIN = "LAST_SUPER_ADMIN";

    /** The problem code the workspace-scope write answers with when the guard fails. */
    public static final String LAST_OWNER = "LAST_OWNER";

    private ScopeOwnerGuard() {
    }

    /**
     * The guard's facts for one scope.
     *
     * @param ownerRoleId  the system preset id the scope protects ({@code SUPER_ADMIN} / {@code WS_OWNER})
     * @param activeHolders usable bindings of that role in that scope right now
     * @param reasonCode    the problem code the write side would answer with if the guard failed
     */
    public record Facts(UUID ownerRoleId, long activeHolders, String reasonCode) {

        /** Does the current state already satisfy I5? The write side's post-state question. */
        public boolean holdsUsableOwner() {
            return meetsMinimum(activeHolders);
        }

        /**
         * Would dropping <b>this</b> binding still satisfy I5?
         *
         * <p>{@code uq_role_bindings} (V87) makes {@code (subject, role, scope)} unique, so one row
         * is exactly one holder. A row whose subject is not usable (DISABLED or soft-deleted) is not
         * counted in {@link #activeHolders}, so removing it can never take the count to zero; the
         * read side must <b>not</b> call it the last holder. {@code subjectUsable} is the fact the
         * binding view already has to fetch; the caller passes {@code true} only for an ACTIVE,
         * non-deleted account.</p>
         *
         * <p>Rows of any other role are always removable — this guard protects the one role the write
         * side protects.</p>
         */
        public boolean keepsOwnerAfterRemoval(UUID roleId, boolean subjectUsable) {
            if (!ownerRoleId.equals(roleId)) {
                return true;
            }
            if (!subjectUsable) {
                return true;
            }
            return meetsMinimum(activeHolders - 1);
        }
    }

    /** Is {@code holders} enough to satisfy I5? Both write-side checks read the threshold here. */
    public static boolean meetsMinimum(long holders) {
        return holders >= MINIMUM_USABLE_HOLDERS;
    }

    /**
     * Read-side entry for the instance scope: the facts, or empty when the system role is absent.
     *
     * <p>Empty is a <b>read-side</b> degradation. A schema without {@code SUPER_ADMIN} (the H2 lane
     * builds tables from entities with Flyway disabled) has no super-admin binding to judge, so the
     * honest answer is "this face carries no guard facts" and every row stays removable. The write
     * side must not use this method — see {@link #requireInstanceFacts}.</p>
     */
    public static Optional<Facts> instanceFacts(GrantPresetRepository roles,
                                                GrantPresetBindingRepository bindings) {
        return roles.findByName(SystemGrantPresetCatalog.SUPER_ADMIN)
                .map(role -> new Facts(role.getId(),
                        bindings.countActiveUserBindingsForRole(role.getId(), UserStatus.ACTIVE),
                        LAST_SUPER_ADMIN));
    }

    /** Read-side entry for one workspace scope; empty when {@code WS_OWNER} is absent. */
    public static Optional<Facts> workspaceFacts(GrantPresetRepository roles,
                                                 GrantPresetBindingRepository bindings,
                                                 UUID workspaceId) {
        return roles.findByName(SystemGrantPresetCatalog.WS_OWNER)
                .map(role -> new Facts(role.getId(),
                        bindings.countActiveUserBindingsForRoleInWorkspace(role.getId(), workspaceId,
                                UserStatus.ACTIVE),
                        LAST_OWNER));
    }

    /** Scope-aware read-side entry: the facts for whatever scope the view is about to render. */
    public static Optional<Facts> facts(GrantPresetRepository roles, GrantPresetBindingRepository bindings,
                                        AccessScope scope) {
        return scope.isInstance()
                ? instanceFacts(roles, bindings)
                : workspaceFacts(roles, bindings, scope.id());
    }

    /**
     * Write-side entry for the instance scope: the facts, or fail closed.
     *
     * <p>A missing {@code SUPER_ADMIN} row means V87 was never applied to a database that is
     * accepting binding writes; treating that as "no guard needed" would let a full-set PUT empty the
     * instance. The message is the one {@code requireScopeKeepsItsOwner} used inline before this
     * class existed, so the write side's observable failure is unchanged.</p>
     */
    public static Facts requireInstanceFacts(GrantPresetRepository roles,
                                             GrantPresetBindingRepository bindings) {
        GrantPreset superAdmin = roles.findByName(SystemGrantPresetCatalog.SUPER_ADMIN)
                .orElseThrow(() -> new IllegalStateException(
                        "System role SUPER_ADMIN is missing (V87 must have been applied)"));
        return new Facts(superAdmin.getId(),
                bindings.countActiveUserBindingsForRole(superAdmin.getId(), UserStatus.ACTIVE),
                LAST_SUPER_ADMIN);
    }

    /** Write-side entry for one workspace scope: the facts, or fail closed (same reasoning). */
    public static Facts requireWorkspaceFacts(GrantPresetRepository roles,
                                              GrantPresetBindingRepository bindings, UUID workspaceId) {
        GrantPreset workspaceOwner = roles.findByName(SystemGrantPresetCatalog.WS_OWNER)
                .orElseThrow(() -> new IllegalStateException(
                        "System role WS_OWNER is missing (V87 must have been applied)"));
        return new Facts(workspaceOwner.getId(),
                bindings.countActiveUserBindingsForRoleInWorkspace(workspaceOwner.getId(), workspaceId,
                        UserStatus.ACTIVE),
                LAST_OWNER);
    }
}
