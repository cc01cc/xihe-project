import { computed, onMounted } from "vue";
import { useQuery } from "@tanstack/vue-query";
import { useT } from "@/i18n/useT";
import type { ApiOrgUnitMember } from "../../../composables/api";
import { fetchInstanceBindings, rbacQueryKeys } from "../../../composables/queries/rbacQueries";
import type { useAuthStore } from "../../../stores/auth";

type AuthStore = ReturnType<typeof useAuthStore>;

export interface UseOrgMemberGuardsOptions {
    auth: AuthStore;
}

/**
 * 成员写操作护栏。
 *
 * <p>身份只看登录账号与实例能力/原子；超管只看实例角色绑定里的 `SUPER_ADMIN` 角色身份，
 * 不按显示名或成员名特判。绑定读不到时 fail-closed：移出统一禁止并给出可读原因，
 * 不把「不知道是不是超管」当成「不是超管」。</p>
 */
export function useOrgMemberGuards(options: UseOrgMemberGuardsOptions) {
    const t = useT();

    /**
     * 实例绑定是实例级字典：一次会话内基本不变，且授权总览/成员抽屉读的是同一份数据。
     * 所以状态机交给 Vue Query，读不到（isSuccess 为假）时**同样 fail-closed**：
     * 「不知道是不是超管」不许当成「不是超管」。
     */
    const instanceBindingsQuery = useQuery({
        queryKey: rbacQueryKeys.instanceBindings(),
        queryFn: fetchInstanceBindings,
    });
    const superAdminDirectory = computed<Set<string>>(() => {
        const bindings = instanceBindingsQuery.data.value?.bindings ?? [];
        return new Set(
            bindings.filter((row) => row.roleName === "SUPER_ADMIN").map((row) => row.subjectId),
        );
    });
    const superAdminKnown = computed(() => instanceBindingsQuery.isSuccess.value);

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
        return superAdminDirectory.value.has(member.memberId) || isSelfSuperAdmin(member);
    }

    /**
     * 守卫是内建系统预置（`origin=SYSTEM_PRESET`），不是普通用户账号。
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
        // 更具体的原因优先。超管自锁是比「不能改自己」更强的约束，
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

    function detailBlockedReason(member: ApiOrgUnitMember): string {
        const remove = removeReason(member);
        return remove;
    }

    const batchMoveBlockedReason = computed(() => {
        const permission = permissionGuardReason();
        if (permission) return permission;
        return canManageMembers.value ? "" : t("orgMembers.guardManageMembers");
    });
    onMounted(() => {
        // 只保留权限投影这一条：绑定目录由 useQuery 在组件挂载时自己取，
        // 已有缓存（例如成员抽屉先打开过）就直接复用，不再重复请求。
        void options.auth.ensureSelfPermissions();
    });

    return {
        isSelf,
        isSuperAdmin,
        isSystemPreset,
        moveReason,
        removeReason,
        detailBlockedReason,
        batchMoveBlockedReason,
    };
}
