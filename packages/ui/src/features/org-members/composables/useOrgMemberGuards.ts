import { computed, onMounted, ref, watch, type Ref } from "vue";
import { useI18n } from "vue-i18n";
import { api, type ApiBindingRow, type ApiOrgUnitMember } from "../../../composables/api";
import type { useAuthStore } from "../../../stores/auth";

type AuthStore = ReturnType<typeof useAuthStore>;
type RolesState = "idle" | "loading" | "gated" | "error" | "ready";

export interface UseOrgMemberGuardsOptions {
    auth: AuthStore;
    rolesState: Ref<RolesState>;
    instanceBindings: Ref<ApiBindingRow[]>;
}

/**
 * task-1474：成员写操作护栏。
 *
 * <p>身份只看登录账号与实例能力/原子；超管只看实例角色绑定里的 `SUPER_ADMIN` 角色身份，
 * 不按显示名或成员名特判。绑定读不到时 fail-closed：移出统一禁止并给出可读原因，
 * 不把「不知道是不是超管」当成「不是超管」。</p>
 */
export function useOrgMemberGuards(options: UseOrgMemberGuardsOptions) {
    const { t } = useI18n();
    const superAdminDirectory = ref<Set<string>>(new Set());
    const superAdminDirectoryState = ref<"idle" | "loading" | "ready" | "error">("idle");

    const superAdminIds = computed(() => {
        if (options.rolesState.value === "ready") {
            return new Set(
                options.instanceBindings.value
                    .filter((row) => row.roleName === "SUPER_ADMIN")
                    .map((row) => row.subjectId),
            );
        }
        return superAdminDirectory.value;
    });
    const superAdminKnown = computed(
        () => options.rolesState.value === "ready" || superAdminDirectoryState.value === "ready",
    );

    async function loadSuperAdminDirectory(): Promise<void> {
        if (options.rolesState.value === "ready" || superAdminDirectoryState.value === "loading") {
            return;
        }
        superAdminDirectoryState.value = "loading";
        try {
            const set = await api.getBindings("instance");
            superAdminDirectory.value = new Set(
                set.bindings
                    .filter((row) => row.roleName === "SUPER_ADMIN")
                    .map((row) => row.subjectId),
            );
            superAdminDirectoryState.value = "ready";
        } catch {
            superAdminDirectory.value = new Set();
            superAdminDirectoryState.value = "error";
        }
    }

    function isSelf(member: ApiOrgUnitMember): boolean {
        return (
            !!options.auth.user &&
            member.memberKind === "human" &&
            member.memberId === options.auth.user.id
        );
    }

    function isSelfSuperAdmin(member: ApiOrgUnitMember): boolean {
        return isSelf(member) && options.auth.isInstanceSuper;
    }

    function isSuperAdmin(member: ApiOrgUnitMember): boolean {
        return superAdminIds.value.has(member.memberId) || isSelfSuperAdmin(member);
    }

    /**
     * task-1909 ⑥：守卫是内建系统预置（`origin=SYSTEM_PRESET`），不是普通用户账号。
     * 只认服务端 `origin` 投影，不按 `memberKind`、显示名或 id 前缀推断 —— 人类成员永远
     * 没有 `origin`，普通智能体是 `USER`，两者都不该被标成系统预置。
     */
    function isSystemPreset(member: ApiOrgUnitMember): boolean {
        return member.memberKind === "agent_principal" && member.origin === "SYSTEM_PRESET";
    }

    function permissionGuardReason(): string {
        if (
            options.auth.selfPermissionsStatus === "idle" ||
            options.auth.selfPermissionsStatus === "loading"
        ) {
            return t("orgMembers.guardPermissionsLoading");
        }
        if (options.auth.selfPermissionsStatus === "error") {
            return t("orgMembers.guardPermissionsUnread");
        }
        return "";
    }

    const canManageMembers = computed(() =>
        options.auth.hasInstanceAtom("MANAGE_ORG_UNIT_MEMBERS"),
    );

    function moveReason(member: ApiOrgUnitMember): string {
        const permission = permissionGuardReason();
        if (permission) return permission;
        if (!canManageMembers.value) return t("orgMembers.guardManageMembers");
        // task-1558：更具体的原因优先。超管自锁是比「不能改自己」更强的约束，
        // 必须排在 isSelf 之前，否则超管账号永远只看到 self 文案。
        if (isSelfSuperAdmin(member)) return t("orgMembers.guardSelfSuperAdmin");
        if (isSelf(member)) return t("orgMembers.guardSelf");
        return "";
    }

    function removeReason(member: ApiOrgUnitMember): string {
        const blocked = moveReason(member);
        if (blocked) return blocked;
        if (!superAdminKnown.value) return t("orgMembers.guardSuperUnknown");
        if (isSuperAdmin(member)) return t("orgMembers.guardSuperAdmin");
        return "";
    }

    function roleReason(member: ApiOrgUnitMember): string {
        const permission = permissionGuardReason();
        if (permission) return permission;
        if (!options.auth.canManageRoles) return t("orgMembers.guardManageRoles");
        if (isSelf(member)) return t("orgMembers.guardSelf");
        if (member.memberKind !== "human") return t("orgMembers.batchAgentRole");
        return "";
    }

    function detailBlockedReason(member: ApiOrgUnitMember): string {
        const reasons: string[] = [];
        if (member.memberKind === "human") {
            const role = roleReason(member);
            if (role) reasons.push(role);
        }
        const remove = removeReason(member);
        if (remove) reasons.push(remove);
        return [...new Set(reasons)].join(" · ");
    }

    const batchMoveBlockedReason = computed(() => {
        const permission = permissionGuardReason();
        if (permission) return permission;
        return canManageMembers.value ? "" : t("orgMembers.guardManageMembers");
    });
    const batchRoleBlockedReason = computed(() => {
        const permission = permissionGuardReason();
        if (permission) return permission;
        if (!options.auth.canManageRoles) return t("orgMembers.guardManageRoles");
        if (options.rolesState.value === "error") return t("orgMembers.roleUnread");
        if (options.rolesState.value !== "ready") return t("orgMembers.roleLoading");
        return "";
    });

    watch(options.rolesState, (state) => {
        if (state === "gated" || state === "error") void loadSuperAdminDirectory();
    });

    onMounted(() => {
        void options.auth.ensureSelfPermissions();
        if (!options.auth.canManageRoles && options.rolesState.value !== "ready") {
            void loadSuperAdminDirectory();
        }
    });

    return {
        isSelf,
        isSuperAdmin,
        isSystemPreset,
        moveReason,
        removeReason,
        roleReason,
        detailBlockedReason,
        batchMoveBlockedReason,
        batchRoleBlockedReason,
    };
}
