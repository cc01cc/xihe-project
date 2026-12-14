/**
 * 主体详情抽屉的**角色读面与执行权限**：角色列表加载、WS_RUNNER 实例档绑定、执行开关。
 *
 * <p>从 `AgentPrincipalDetailDrawer.vue` 的 `<script>` 整段外移（模板一行未动）：状态仍由
 * 组件持有并通过 ctx 传入，判据与注释原样搬家。</p>
 */
import { computed } from "vue";
import type { Ref } from "vue";
import { toast } from "vue-sonner";
import { api } from "../../composables/api";
import type { RuntimeTranslate } from "../../i18n/useT";
import { presentCauseError, type ErrorPresentation } from "../../lib/errorMessages";
import type { AgentRoleBinding } from "../../composables/api";

interface RolesExecContext {
    props: {
        principal: { principalId: string } | null;
        workspaceId?: string | null;
        open: boolean;
        execToggle: boolean;
        execToggleEditable: boolean;
    };
    t: RuntimeTranslate;
    K: string;
    roles: Ref<AgentRoleBinding[] | null>;
    rolesError: Ref<ErrorPresentation | null>;
    rolesLoading: Ref<boolean>;
    execBusy: Ref<boolean>;
    execError: Ref<ErrorPresentation | null>;
}

export function useAgentPrincipalRolesExec(ctx: RolesExecContext) {
    const { props, t, K, roles, rolesError, rolesLoading, execBusy, execError } = ctx;

    const rolesPrincipalMissing = computed(
        () => (rolesError.value?.code ?? "") === "AGENT_PRINCIPAL_NOT_FOUND",
    );

    function retryRoles() {
        void loadRoles();
    }

    async function loadRoles() {
        const principalId = props.principal?.principalId;
        if (!principalId) return;
        rolesLoading.value = true;
        rolesError.value = null;
        try {
            const rows = await api.getAgentRoles(props.workspaceId, principalId);
            // 守卫：等待期间可能已切换主体或关闭抽屉。
            if (props.open && props.principal?.principalId === principalId) {
                roles.value = rows;
            }
        } catch (cause) {
            if (props.open && props.principal?.principalId === principalId) {
                roles.value = null;
                rolesError.value = presentCauseError(t, cause, t(K + "rolesLoadFailed"));
            }
        } finally {
            rolesLoading.value = false;
        }
    }

    // ---- 执行权限 ----------------------------------------------------------
    // 判据：执行 = 实例层 reach（WS_RUNNER，instance scope）+ 工作区层 cap 两级授权。
    // 这里只读/写**实例层那一半**；工作区侧仍由各自快照生效，所以文案必须写明，不做「一开就全开」
    // 暗示。行可删性由 CP 决定（seed=false 才允许解绑），UI 不预判。
    const WS_RUNNER_ROLE_NAME = "WS_RUNNER";
    /** CP's fixed system-preset id (V179); the fallback when the role list has no row to read it from. */
    const WS_RUNNER_PRESET_ID = "00000000-0000-4000-8000-000000000011";

    /** 实例档 WS_RUNNER 绑定（存在 = 已授予实例层运行通道）；工作区档同角色不算。 */
    const execBinding = computed<AgentRoleBinding | null>(
        () =>
            roles.value?.find(
                (role) =>
                    role.scopeType === "instance" &&
                    (role.name || "").toUpperCase() === WS_RUNNER_ROLE_NAME,
            ) ?? null,
    );
    const execGranted = computed(() => execBinding.value !== null);

    /**
     * 开关可点条件：宿主声明该层可渲染 + 写门通过（`MANAGE_AGENT_PRINCIPALS` 双门镜像）+ 读面已到齐。
     * 读面未回时禁用但**不**说「没权限」——那是「还不知道」。
     */
    const execSwitchDisabled = computed(
        () =>
            !props.execToggle ||
            !props.execToggleEditable ||
            execBusy.value ||
            rolesLoading.value ||
            roles.value === null,
    );

    async function setExecGrant(enabled: boolean) {
        const principalId = props.principal?.principalId;
        if (!principalId || execBusy.value) return;
        if (!props.execToggleEditable) return;
        if (enabled === execGranted.value) return;
        execBusy.value = true;
        execError.value = null;
        try {
            if (enabled) {
                await api.bindAgentRole(
                    props.workspaceId,
                    principalId,
                    // 实例档绑定用 preset id；已知角色名时优先匹配，回退到 CP 的固定 WS_RUNNER id。
                    roles.value?.find(
                        (role) => (role.name || "").toUpperCase() === WS_RUNNER_ROLE_NAME,
                    )?.roleId ?? WS_RUNNER_PRESET_ID,
                );
            } else {
                const binding = execBinding.value;
                if (!binding) return;
                await api.unbindAgentRole(props.workspaceId, principalId, binding.bindingId);
            }
            // 写后重取：状态只认 CP 回包，不本地翻转。
            await loadRoles();
            if (props.open && props.principal?.principalId === principalId) {
                toast.success(t(K + (enabled ? "execEnabled" : "execDisabled")));
            }
        } catch (cause) {
            const failure = presentCauseError(t, cause, t(K + "execFailed"));
            if (props.open && props.principal?.principalId === principalId) {
                execError.value = failure;
            }
            // 失败可能已部分生效（先绑后解不适用此处，但 CP 可能已写）；重读取真值。
            await loadRoles().catch(() => undefined);
        } finally {
            execBusy.value = false;
        }
    }

    return {
        execBinding,
        execGranted,
        execSwitchDisabled,
        loadRoles,
        retryRoles,
        rolesPrincipalMissing,
        setExecGrant,
    };
}
