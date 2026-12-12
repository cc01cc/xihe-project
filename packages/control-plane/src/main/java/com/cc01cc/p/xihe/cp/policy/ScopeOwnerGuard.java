package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import java.util.Optional;
import java.util.UUID;

public final class ScopeOwnerGuard {
    private static final long MINIMUM_USABLE_HOLDERS = 1;
    public static final String LAST_SUPER_ADMIN = "LAST_SUPER_ADMIN";
    public static final String LAST_OWNER = "LAST_OWNER";
    private ScopeOwnerGuard() {
    }
    public record Facts(UUID ownerRoleId, long activeHolders, String reasonCode) {
        public boolean holdsUsableOwner() {
            return meetsMinimum(activeHolders);
        }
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
    public static boolean meetsMinimum(long holders) {
        return holders >= MINIMUM_USABLE_HOLDERS;
    }
    public static Optional<Facts> instanceFacts(GrantPresetRepository roles,
                                                GrantPresetBindingRepository bindings) {
        return roles.findByName(SystemGrantPresetCatalog.SUPER_ADMIN)
                .map(role -> new Facts(role.getId(),
                        bindings.countActiveUserBindingsForRole(role.getId(), UserStatus.ACTIVE),
                        LAST_SUPER_ADMIN));
    }
    public static Optional<Facts> workspaceFacts(GrantPresetRepository roles,
                                                 GrantPresetBindingRepository bindings,
                                                 UUID workspaceId) {
        return roles.findByName(SystemGrantPresetCatalog.WS_OWNER)
                .map(role -> new Facts(role.getId(),
                        bindings.countActiveUserBindingsForRoleInWorkspace(role.getId(), workspaceId,
                                UserStatus.ACTIVE),
                        LAST_OWNER));
    }
    public static Optional<Facts> facts(GrantPresetRepository roles, GrantPresetBindingRepository bindings,
                                        AccessScope scope) {
        return scope.isInstance()
                ? instanceFacts(roles, bindings)
                : workspaceFacts(roles, bindings, scope.id());
    }
    public static Facts requireInstanceFacts(GrantPresetRepository roles,
                                             GrantPresetBindingRepository bindings) {
        GrantPreset superAdmin = roles.findByName(SystemGrantPresetCatalog.SUPER_ADMIN)
                .orElseThrow(() -> new IllegalStateException(
                        "System role SUPER_ADMIN is missing (V87 must have been applied)"));
        return new Facts(superAdmin.getId(),
                bindings.countActiveUserBindingsForRole(superAdmin.getId(), UserStatus.ACTIVE),
                LAST_SUPER_ADMIN);
    }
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
