/**
 * Auth store 的**权限判据**：能力位 / 动作原子 / 工作区角色三态。
 *
 * <p>从 `stores/auth.ts` 抽出：这一层只读 store 的三个 ref（token / user / workspace）与
 * 服务端投影，不写会话；判据与注释（CP parity 的出处）随实现原样搬家，行为不变。</p>
 */
import { computed, ref } from "vue";
import type { Ref } from "vue";
import { api, type ApiWorkspace, type SelfPermissionsView } from "../composables/api";
import { logger } from "../lib/logger";
import { EMPTY_USER_CAPABILITIES, type User, type UserCapabilities } from "../types";
import { bareAtom, bareAtoms } from "./authAtoms";

interface AuthCapabilityContext {
    token: Ref<string | null>;
    user: Ref<User | null>;
    workspace: Ref<ApiWorkspace | null>;
}

export function useAuthCapabilities(ctx: AuthCapabilityContext) {
    const { token, user, workspace } = ctx;

    const capabilities = computed<UserCapabilities>(
            () => user.value?.capabilities ?? EMPTY_USER_CAPABILITIES,
        ),
        isAdmin = computed(() => capabilities.value.isInstanceAdmin),
        /** `cap:instance:super` — the full-permission system role (implies {@link isAdmin}). */
        isInstanceSuper = computed(() => capabilities.value.isInstanceSuper);

    /** 权限面按 action atom 判定，原子来自 /me/permissions；失败 fail-closed。 */
    const ATOM_MANAGE_ROLES = "MANAGE_ROLES";
    /**
     * `READ_INSTANCE_CONTENT`（`tool/ToolFaceRegistry.java:75`）：CP 用它守**实例内容读面** ——
     * `config/ConfigController.java:89-90`（`canReadInstanceContent()`）+ `:207-220`（`GET /config/{domain}`
     * 的非白名单域）+ `:319`（`/config/{domain}/meta?layer=instance`）；`service/AgentTemplateService.java:252-255`
     * 用它决定能否读 instance 层智能体模板。**这是动作原子，不是能力位** —— 两者互不蕴含。
     */
    const ATOM_READ_INSTANCE_CONTENT = "READ_INSTANCE_CONTENT";
    /**
     * `MANAGE_WORKSPACE_POLICY`（`tool/ToolFaceRegistry.java:91`）：`policy/PolicyController.java:166-168`
     * 的 `isAdmin()` **就是它**（不是 `cap:instance:admin`）⇒ 工具面读写面的对端判据是动作原子。
     */
    const ATOM_MANAGE_WORKSPACE_POLICY = "MANAGE_WORKSPACE_POLICY";
    const selfPermissions = ref<SelfPermissionsView | null>(null);
    /**
     * 投影的**读取状态**，与「投影内容」分开存。
     *
     * <p>为什么必须分开：selfPermissions === null 同时代表「还没读」与「读失败」两种情况，
     * 消费方只看内容就把两者都渲染成「账号缺原子」—— 真管理员在加载中/读取失败时看到确定性的
     * 拒绝文案（delay/abort 因果探针实测）。状态是 SSOT，写门三态由它派生。</p>
     *
     */
    const selfPermissionsStatus = ref<"idle" | "loading" | "ready" | "error">("idle");
    let selfPermissionsRequest: Promise<boolean> | null = null;
    /** Instance-scope atom names; workspace-scope atoms live under `workspaces[].permissions` and
     * must never unlock an instance-scope surface. */
    const instanceAtoms = computed<Set<string>>(() =>
        bareAtoms(
            (selfPermissions.value?.instancePermissions ?? []).map((atom) => atom.actionClass),
        ),
    );

    /**
     * CP parity for {@link ATOM_MANAGE_ROLES}: `holdsActionAtom(atom)` on `RequesterAuthority` is a
     * *membership* test over the instance-scope rows (no resource matching, unlike `allowsForUser`),
     * so the UI must ignore `resource` here or it would hide a tab CP would serve.
     */
    function hasInstanceAtom(actionClass: string): boolean {
        const bare = bareAtom(actionClass);
        return bare !== null && instanceAtoms.value.has(bare);
    }
    const canManageRoles = computed(() => hasInstanceAtom(ATOM_MANAGE_ROLES));

    /**
     * 实例**内容**读面（配置域 + 智能体模板）：镜像 `ConfigController.java:89-90` 与
     * `AgentTemplateService.java:252-255` 的同一个原子。**不要换成 `isAdmin`** —— 能力位与这个原子
     * 互不蕴含（`auth/CapabilityProjectionService.java:80`），换了就变成新的不同轴。
     */
    const canReadInstanceContent = computed(() => hasInstanceAtom(ATOM_READ_INSTANCE_CONTENT));

    /**
     * 工具面（`/policy/tool-faces`）读写判据：镜像 `policy/PolicyController.java:166-168` 的 `isAdmin()`，
     * 那里查的是 `MANAGE_WORKSPACE_POLICY` 原子。**`cap:instance:admin` 不是它的对端**。
     */
    const canManageWorkspacePolicy = computed(() => hasInstanceAtom(ATOM_MANAGE_WORKSPACE_POLICY));

    /**
     * 设置区「实例层可见 / 可写」判据必须与 CP 同源。CP 的 `ConfigController`
     * 与 `ConfigLockController` 放行实例层用的是 capability `cap:instance:admin`，
     * 它由 `GET /me/capabilities` 投影成 `isInstanceAdmin`。这里用一个**名字说清能力位**的
     * 访问器，避免调用点再写 `isAdmin` 这种看起来像角色判断的字面量。
     */
    const hasInstanceAdminCapability = computed(() => capabilities.value.isInstanceAdmin);

    /**
     * Load the atom projection once per session. Single-flight: concurrent callers (settings nav +
     * a settings page) share one request. Failures stay soft — the surface fails closed and a later
     * call retries, while CP remains authoritative.
     */
    function loadSelfPermissions(): Promise<boolean> {
        if (!token.value) return Promise.resolve(false);
        if (selfPermissionsRequest) return selfPermissionsRequest;
        selfPermissionsStatus.value = "loading";
        selfPermissionsRequest = (async () => {
            try {
                selfPermissions.value = await api.getSelfPermissions();
                selfPermissionsStatus.value = "ready";
                return true;
            } catch (cause) {
                selfPermissions.value = null;
                selfPermissionsStatus.value = "error";
                logger.warn(
                    "Failed to load self permissions: " +
                        (cause instanceof Error ? cause.message : cause),
                );
                return false;
            } finally {
                selfPermissionsRequest = null;
            }
        })();
        return selfPermissionsRequest;
    }

    /** Idempotent: returns true when the projection is available (fresh or cached). */
    function ensureSelfPermissions(): Promise<boolean> {
        if (selfPermissions.value !== null) return Promise.resolve(true);
        return loadSelfPermissions();
    }

    function clearSelfPermissions() {
        selfPermissions.value = null;
        selfPermissionsStatus.value = "idle";
        selfPermissionsRequest = null;
    }

    /** 工作区权限读投影；成员管理面对端是 workspaceAdmin 能力位，不能映射到原子。 */
    const ATOM_WRITE_WORKSPACE_CONTENT = "WRITE_WORKSPACE_CONTENT";
    /** 当前工作区在投影里的那一条；`null` = 还没读到 / 不是成员（两者都不等于「无权」）。 */
    const workspaceProjection = computed(() => {
        const id = workspace.value?.id;
        if (!id) return null;
        return (selfPermissions.value?.workspaces ?? []).find((w) => w.workspaceId === id) ?? null;
    });
    /**
     * 工作区级判据只认**通配资源**的原子：`WRITE_WORKSPACE_CONTENT@file-1` 是对单个文件的授权，
     * 不能据此打开整个工作区的写面（与 `hasInstanceAtom` 的成员测试口径不同，那边 CP 就是成员测试）。
     */
    const workspaceAtoms = computed<Set<string>>(() => {
        const rows = workspaceProjection.value?.permissions ?? [];
        return bareAtoms(
            rows.filter((a) => !a.resource || a.resource === "*").map((a) => a.actionClass),
        );
    });
    function hasWorkspaceAtom(actionClass: string): boolean {
        const bare = bareAtom(actionClass);
        return bare !== null && workspaceAtoms.value.has(bare);
    }
    /** 投影已读到**且**含当前工作区 —— 只有这时原子判据才算权威（三态同源）。 */
    const workspacePermissionsKnown = computed(
        () => selfPermissionsStatus.value === "ready" && workspaceProjection.value !== null,
    );
    /**
     * `workspace:admin` for one workspace. An instance administrator administers every workspace
     * (CP's `AuthzContext.canWorkspaceAdmin` resolves the same way), so the local check includes the
     * instance capability on top of the explicit id list.
     */
    function canWorkspaceAdmin(workspaceId: string | null | undefined): boolean {
        if (isAdmin.value) return true;
        if (!workspaceId) return false;
        return capabilities.value.workspaceAdminOf.includes(workspaceId);
    }
    /**
     * Role matrix. A response without `workspaceRole` falls back
     * to owner/EDITOR inference so an old CP build does not hide every write
     * control; the server still enforces the role.
     */
    const workspaceRole = computed<"OWNER" | "EDITOR" | "VIEWER">(() => {
        const explicit = workspace.value?.workspaceRole;
        if (explicit === "OWNER" || explicit === "EDITOR" || explicit === "VIEWER") {
            return explicit;
        }
        const ownerId = workspace.value?.ownerId;
        return ownerId && user.value?.id && ownerId === user.value.id ? "OWNER" : "EDITOR";
    });
    /**
     * 投影可用时**只**看原子；不可用时回落 CP 自己给的 `canWrite`（仍是服务端权威），
     * 最后才是按角色推断 —— 那条分支只为「CP 不返回投影」保留，**不是**主判据。
     */
    const canWriteWorkspace = computed(() => {
        if (workspacePermissionsKnown.value) return hasWorkspaceAtom(ATOM_WRITE_WORKSPACE_CONTENT);
        return workspace.value?.canWrite ?? workspaceRole.value !== "VIEWER";
    });
    /** 管理面 = `workspace:admin` 能力位（实例管理员对工作区同样成立，见 canWorkspaceAdmin 的 CP parity）。 */
    const canManageWorkspace = computed(
        () =>
            canWorkspaceAdmin(workspace.value?.id) ||
            workspaceProjection.value?.workspaceAdmin === true,
    );

    /** 能力位三态；工作区未定前不得把加载态当成已确定。 */
    const workspaceRoleKnown = computed(
        () =>
            workspace.value !== null &&
            Boolean(workspace.value.workspaceRole || (workspace.value.ownerId && user.value?.id)),
    );

    /**
     * The members tab is visible to OWNER/EDITOR and hidden
     * VIEWER 不可见。CP stays authoritative (list returns 403 for VIEWER anyway).
     *
     * `undefined`（未知）**不等于**无权 —— 调用方"未知时不销毁子树、不回落 tab"，
     * 只有确定 `false` 才隐藏/回落。
     */
    const canViewMembers = computed<boolean | undefined>(() => {
        // 投影可用时按原子/能力位判（可写或可管理 ⇒ 可见），不看 VIEWER 这个名字。
        if (workspacePermissionsKnown.value) {
            return canWriteWorkspace.value || canManageWorkspace.value;
        }
        return workspaceRoleKnown.value ? workspaceRole.value !== "VIEWER" : undefined;
    });

    /**
     * Workspace OWNER (or instance ADMIN) may
     * classify tools. The client only decides whether to offer the affordance;
     * CP remains authoritative and returns 403 otherwise.
     */
    const canClassifyTools = computed(() => {
        if (isAdmin.value) return true;
        return canManageWorkspace.value;
    });

    return {
        capabilities,
        isAdmin,
        isInstanceSuper,
        ATOM_MANAGE_ROLES,
        ATOM_READ_INSTANCE_CONTENT,
        ATOM_MANAGE_WORKSPACE_POLICY,
        selfPermissions,
        selfPermissionsStatus,
        instanceAtoms,
        hasInstanceAtom,
        canManageRoles,
        canReadInstanceContent,
        canManageWorkspacePolicy,
        hasInstanceAdminCapability,
        loadSelfPermissions,
        ensureSelfPermissions,
        clearSelfPermissions,
        ATOM_WRITE_WORKSPACE_CONTENT,
        workspaceProjection,
        workspaceAtoms,
        hasWorkspaceAtom,
        workspacePermissionsKnown,
        canWorkspaceAdmin,
        workspaceRole,
        canWriteWorkspace,
        canManageWorkspace,
        workspaceRoleKnown,
        canViewMembers,
        canClassifyTools,
    };
}
