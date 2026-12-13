import { defineStore } from "pinia";
import { ref, computed } from "vue";
import {
    api,
    type ApiWorkspace,
    onAuthTokensRefreshed,
    registerForceLogout,
    registerWorkspaceContextRequired,
} from "../composables/api";
import { logger, rotateAnonSessionId } from "../lib/logger";
import {
    clearTabWorkspace,
    readTabWorkspaceId,
    writeTabWorkspace,
    type TabWorkspace,
} from "../lib/workspaceContext";

import { onRemoteLogout } from "../services/authChannel";

import { useConfigStore } from "./config";

import { type User } from "../types";
import { i18n } from "../i18n";

// SPA-route logout. router/index.ts does not import stores, so this is acyclic.
import router from "../router";
import { safeRedirect } from "../router/safeRedirect";
import { readStoredUser, readStoredWorkspace } from "./authStorage";
import { useAuthCapabilities } from "./authCapabilities";
import { useFirstRunWorkspace } from "./authFirstRunWorkspace";
import { useAuthErrorMapper } from "./authErrors";
import { useAuthSessionTeardown } from "./authSession";

export { bareAtom } from "./authAtoms";

export const useAuthStore = defineStore("auth", () => {
    const token = ref<string | null>(localStorage.getItem("xihe-token")),
        refreshToken = ref<string | null>(localStorage.getItem("xihe-refresh-token")),
        user = ref<User | null>(readStoredUser()),
        workspace = ref<ApiWorkspace | null>(readStoredWorkspace()),
        loading = ref(false),
        error = ref<string | null>(null),
        workspaceSeedPending = ref(false),
        workspaceSeedError = ref<string | null>(null),
        /** 仅诊断面（可展开区/日志）可见的后端原始 detail。 */
        errorDetail = ref<string | null>(null),
        lastError = ref<{ code: string; retryAfterSeconds?: number } | null>(null);

    const isAuthenticated = computed(() => !!token.value),
        /** name → username → email；三者皆无给本地化明确文案，不用 ''/'—'/硬编码英文冒充身份。 */
        userName = computed(
            () =>
                user.value?.name ??
                user.value?.username ??
                user.value?.email ??
                i18n.global.t("common.unnamedUser"),
        );
    /**
     * Authority comes from the capability projection, never from a
     * role string. A cached user carries no capabilities until
     * {@link refreshCapabilities} runs, so the default is "no capability" — CP stays authoritative
     * either way (a hidden entry is a UX affordance, not an authorization decision).
     */
    const {
        capabilities,
        isAdmin,
        isInstanceSuper,
        selfPermissions,
        selfPermissionsStatus,
        hasInstanceAtom,
        canManageRoles,
        canReadInstanceContent,
        canManageWorkspacePolicy,
        hasInstanceAdminCapability,
        ensureSelfPermissions,
        clearSelfPermissions,
        canWorkspaceAdmin,
        workspaceRole,
        canWriteWorkspace,
        canManageWorkspace,
        canViewMembers,
        canClassifyTools,
    } = useAuthCapabilities({ token, user, workspace });

    function _saveToken(session: {
        accessToken: string;
        user: User;
        workspace: ApiWorkspace | null;
        refreshToken?: string;
    }) {
        token.value = session.accessToken;
        user.value = session.user;
        workspace.value = session.workspace;
        // A new session invalidates the atom projection fetched for the previous one.
        clearSelfPermissions();
        localStorage.setItem("xihe-token", session.accessToken);
        localStorage.setItem("xihe-user", JSON.stringify(user.value));
        if (session.refreshToken) {
            refreshToken.value = session.refreshToken;
            localStorage.setItem("xihe-refresh-token", session.refreshToken);
        }
        // The login response's workspace is a *fallback*, not the
        // user's choice. The post-auth landing decides from the real list: exactly
        // one workspace is selected, zero/many clears the tab context for the picker.
        // New authentication session: rotate the anonymous telemetry session id.
        rotateAnonSessionId();
    }

    /** 采用守卫写下的会话；不清 tab 上下文（守卫刚写入的就是本次目标工作区）。 */
    function adoptGuardSession(session: {
        accessToken: string;
        user: User;
        // 守卫传进来的可能是"上次 tab 上下文"（只有 id/name/role），
        // 未必是完整的 /workspaces 视图对象；store 这里与 `readWorkspace()` 一样按
        // `ApiWorkspace` 视图使用，缺字段时由调用方/后续刷新补齐。
        workspace: TabWorkspace | ApiWorkspace | null;
        refreshToken?: string;
    }) {
        token.value = session.accessToken;
        user.value = session.user;
        workspace.value = session.workspace as ApiWorkspace | null;
        // The guard session replaces the subject; atom projection must be re-fetched.
        clearSelfPermissions();
        localStorage.setItem("xihe-token", session.accessToken);
        localStorage.setItem("xihe-user", JSON.stringify(session.user));
        if (session.refreshToken) {
            refreshToken.value = session.refreshToken;
            localStorage.setItem("xihe-refresh-token", session.refreshToken);
        }
        rotateAnonSessionId();
    }

    /**
     * Identifier is email or username.
     *
     * The login response is not workspace intent, so landing still
     * resolves from the real list. A first-run login can race the content seeder:
     * zero workspaces is not "no workspace", it is "not ready yet".
     */
    async function login(identifier: string, password: string) {
        loading.value = true;
        error.value = null;
        errorDetail.value = null;
        lastError.value = null;
        try {
            const res = await api.login(identifier, password);
            const ws =
                res.workspace ??
                (res.workspaceId ? { id: res.workspaceId, name: "Default Workspace" } : null);
            _saveToken({
                accessToken: res.accessToken,
                user: res.user,
                workspace: ws,
                refreshToken: res.refreshToken,
            });
            clearSessionCaches();
            await awaitFirstRunWorkspace();
            if (workspaceSeedError.value !== null) return workspaceLandingFailed();
            return true;
        } catch (e) {
            applyAuthError(e, "authErrors.loginFailed", "Login");
            return false;
        } finally {
            loading.value = false;
        }
    }

    /** Optional username; blank derives one from email. */
    async function register(input: {
        email: string;
        password: string;
        name: string;
        username?: string;
    }) {
        const { email, password, name, username } = input;
        loading.value = true;
        error.value = null;
        errorDetail.value = null;
        lastError.value = null;
        try {
            const res = await api.register({
                email,
                password,
                name,
                username,
            });
            const ws =
                res.workspace ??
                (res.workspaceId ? { id: res.workspaceId, name: "Default Workspace" } : null);
            _saveToken({
                accessToken: res.accessToken,
                user: res.user,
                workspace: ws,
                refreshToken: res.refreshToken,
            });
            clearSessionCaches();
            await awaitFirstRunWorkspace();
            return true;
        } catch (e) {
            applyAuthError(e, "authErrors.registerFailed", "Registration");
            return false;
        } finally {
            loading.value = false;
        }
    }

    /**
     * First registration can answer before the content seed has created the default workspace.
     * Wait on the seed status instead of sending the user to an empty picker; a terminal failure
     * stays on the onboarding page with an explicit retry action.
     */
    const { awaitFirstRunWorkspace, workspaceLandingFailed, retryFirstRunWorkspace } =
        useFirstRunWorkspace({
            workspace,
            workspaceSeedPending,
            workspaceSeedError,
            error,
            errorDetail,
            lastError,
            selectWorkspace,
        });

    const { applyAuthError } = useAuthErrorMapper({ error, errorDetail, lastError });

    async function refreshCapabilities(): Promise<boolean> {
        if (!token.value) return false;
        try {
            const me = await api.me();
            if (!me?.id) return false;
            user.value = { ...(user.value ?? { id: me.id, email: me.email }), ...me };
            localStorage.setItem("xihe-user", JSON.stringify(user.value));
            return true;
        } catch (e) {
            logger.warn("Failed to refresh capabilities: " + (e instanceof Error ? e.message : e));
            return false;
        }
    }

    const { clearSessionCaches, handleRemoteLogout, logout } = useAuthSessionTeardown({
        token,
        refreshToken,
        user,
        workspace,
        error,
        errorDetail,
        lastError,
        clearSelfPermissions,
    });

    onRemoteLogout(handleRemoteLogout);

    /**
     * Fetches the workspace for this tab. The URL/sessionStorage workspace is
     * authoritative; `/workspaces/current` is only the bootstrap default.
     */
    async function hydrateWorkspace(): Promise<void> {
        if (!token.value) return;
        const tabWorkspaceId = readTabWorkspaceId();
        if (tabWorkspaceId && workspace.value?.id === tabWorkspaceId && workspace.value.ownerId) {
            return;
        }
        try {
            if (!tabWorkspaceId) {
                // Never invent a workspace from the fallback
                // (`/workspaces/current` = first member workspace). "Not chosen yet"
                // is a real state; the router renders the picker for it.
                workspace.value = null;
                return;
            }
            const current = await loadWorkspaceOnce(tabWorkspaceId);
            // **await 之后要复核 tab 上下文**。进入 ws-less（独立会话）时
            // `enterWorkspaceless()` 会把 ref 与 sessionStorage 两份一起清，但本函数在 await 前
            // 就捕获了 `tabWorkspaceId`；直接把结果写回去 ⇒ 已清空的上下文被「复活」，
            // 之后 approvals 轮询与 MCP 握手就继续拿旧工作区身份（ws-less 页上的泄漏源之一）。
            // 结果只写回给**仍然是发起者**的那个上下文，否则丢弃。
            if (readTabWorkspaceId() !== tabWorkspaceId) return;
            workspace.value = current;
            writeTabWorkspace(current);
        } catch (cause) {
            logger.warn("Failed to hydrate current workspace", cause);
            if (tabWorkspaceId) {
                // Stale/deleted tab workspace: do not keep retrying it.
                clearTabWorkspace();
                workspace.value = null;
            }
        }
    }

    /**
     * 首屏同一个工作区的 `GET /workspaces/:id` 会在同一拍里发两次 ——
     * `AppLayout.onMounted` 的 `hydrateWorkspace()` 与 `WorkspaceView.selectSessionForWorkspace`
     * 的 `selectWorkspace()`（实测 t=1170 / t=1171，两份 463 字节同载荷）。这里只做**在途合并**、
     * 不做结果缓存：同 id 的并发调用共享同一个 Promise，settled 即删除。因此
     * `refreshWorkspace()` 的「强制重读」语义不变（重读时没有同 id 在途 ⇒ 真发一次），
     * 「await 之后复核发起者」与 `selectSequence` 取号也由各调用方原样保留。
     */
    const workspaceLoads = new Map<string, Promise<ApiWorkspace>>();

    function loadWorkspaceOnce(workspaceId: string): Promise<ApiWorkspace> {
        const inFlight = workspaceLoads.get(workspaceId);
        if (inFlight) return inFlight;
        const request = api.getWorkspace(workspaceId);
        workspaceLoads.set(workspaceId, request);
        const forget = () => {
            if (workspaceLoads.get(workspaceId) === request) workspaceLoads.delete(workspaceId);
        };
        request.then(forget, forget);
        return request;
    }

    /**
     * Force a workspace re-read after a mutation that changes
     * the root projection (declare/undeclare). `hydrateWorkspace` deliberately
     * short-circuits on a loaded workspace, so the refresh needs its own entry.
     */
    async function refreshWorkspace(): Promise<void> {
        const tabWorkspaceId = readTabWorkspaceId() ?? workspace.value?.id ?? null;
        if (!token.value || !tabWorkspaceId) return;
        try {
            const current = await loadWorkspaceOnce(tabWorkspaceId);
            // 同 hydrateWorkspace —— await 期间上下文可能已被清空（进入 ws-less），
            // 写回会把旧身份复活，因此只有仍是发起者时才落地。
            if (readTabWorkspaceId() !== tabWorkspaceId) return;
            workspace.value = current;
            writeTabWorkspace(current);
        } catch (cause) {
            logger.warn("Failed to refresh the current workspace", cause);
        }
    }

    let selectSequence = 0;

    /** 同 id 缓存可先返回以免阻塞首屏，但必须后台重读根投影；去重归 loadWorkspaceOnce。 */
    async function selectWorkspace(workspaceId: string): Promise<ApiWorkspace> {
        const sequence = ++selectSequence;
        const cached = workspace.value;
        if (cached?.id === workspaceId && (cached.name || cached.workspaceRole)) {
            writeTabWorkspace(cached);
            void refreshProjection(workspaceId, sequence);
            return cached;
        }
        const previousId = workspace.value?.id;
        // Clear the previous workspace's caches before the workspace fetch starts.
        // Route-driven ChatPanel loads can run while this request is in flight; clearing
        // after it settles would discard the target session's freshly loaded branch and
        // strand useChatMessages without a branchId. The target-session load stays scoped
        // to this new workspace, while the previous workspace's cache is still dropped.
        if (previousId !== workspaceId) {
            clearSessionCaches();
        }
        try {
            const selected = await loadWorkspaceOnce(workspaceId);
            if (sequence !== selectSequence) {
                // A newer switch won; never let a late response overwrite it.
                return selected;
            }
            workspace.value = selected;
            writeTabWorkspace(selected);
            // The connection list is workspace-scoped; without this
            // the composer keeps showing the previous workspace's connections.
            useConfigStore().invalidateProviderConnections();
            return selected;
        } catch (cause) {
            if (sequence === selectSequence) {
                workspace.value = null;
                clearTabWorkspace();
            }
            throw cause;
        }
    }

    /**
     * 把缓存命中的旧投影换成 CP 的最新视图。失败只记警告 —— 缓存本身可用，
     * 后台收敛失败不该把用户已经进入的工作区打成错误态（下次进入会再试）。
     */
    async function refreshProjection(workspaceId: string, sequence: number): Promise<void> {
        try {
            const fresh = await loadWorkspaceOnce(workspaceId);
            if (sequence !== selectSequence) return;
            if (workspace.value?.id !== workspaceId) return;
            workspace.value = fresh;
            writeTabWorkspace(fresh);
        } catch (cause) {
            logger.warn("Failed to refresh the workspace projection", cause);
        }
    }

    /**
     * 进入「独立会话」上下文（无工作区）。
     *
     * <p>为什么必须清：CP 的会话读门按 workspace **相等**过滤
     * （`SessionReadAccess#resolve`），带着 tab 工作区头去读一个 `workspace_id IS NULL`
     * 的会话必然 404；只有不带（或空）头的请求才走行探针（`ChatController`）。</p>
     *
     * <p>内存 ref 与 sessionStorage **两份一起清** —— 只清一份会让 `apiAuthHeaders`
     * （读 storage）与 `currentWorkspaceId`（读 ref）分叉。不清会话缓存：左栏那一组仍要
     * 显示用户刚才的会话（调用方先把 live 投影存进按组缓存）。</p>
     */
    function enterWorkspaceless(): void {
        workspace.value = null;
        clearTabWorkspace();
    }

    const currentWorkspaceId = computed(() => workspace.value?.id ?? null);

    // Silent refresh (api.ts) writes new tokens to localStorage; keep the
    // in-memory refs in sync and route via SPA instead of window.location.href.
    onAuthTokensRefreshed((accessToken) => {
        token.value = accessToken;
        refreshToken.value = localStorage.getItem("xihe-refresh-token");
    });
    registerForceLogout(() => {
        logout();
        // 回跳目标一律过 `safeRedirect`。原样塞
        // `window.location.pathname + window.search`，而登出后浏览器已经停在
        // `/login?redirect=…` 上 ⇒ 下一次登出把上一次的登录页 URL 再套一层，
        // 并发 401 就会累积成 `/login?redirect=/login?redirect=…` 的自增链。
        router.push({
            name: "login",
            query: { redirect: safeRedirect(window.location.pathname + window.location.search) },
        });
    });
    // 409 WORKSPACE_CONTEXT_REQUIRED is a recoverable state (authenticated, no workspace
    // context). Clear the tab context so the router guard does not bounce straight back into the
    // missing workspace, then open the picker — the account keeps its session.
    registerWorkspaceContextRequired(() => {
        clearTabWorkspace();
        if (window.location.pathname !== "/workbench" && window.location.pathname !== "/login") {
            void router.push({ name: "workbench-home" });
        }
    });

    return {
        token,
        user,
        workspace,
        loading,
        error,
        errorDetail,
        lastError,
        workspaceSeedPending,
        workspaceSeedError,
        isAuthenticated,
        userName,
        capabilities,
        isAdmin,
        hasInstanceAdminCapability,
        isInstanceSuper,
        selfPermissions,
        selfPermissionsStatus,
        hasInstanceAtom,
        canManageRoles,
        canReadInstanceContent,
        canManageWorkspacePolicy,
        ensureSelfPermissions,
        canWorkspaceAdmin,
        canClassifyTools,
        workspaceRole,
        canWriteWorkspace,
        canManageWorkspace,
        canViewMembers,
        currentWorkspaceId,
        enterWorkspaceless,
        login,
        register,
        retryFirstRunWorkspace,
        adoptGuardSession,
        refreshCapabilities,
        logout,
        hydrateWorkspace,
        refreshWorkspace,
        selectWorkspace,
    };
});
