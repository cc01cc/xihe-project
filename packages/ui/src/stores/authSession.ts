/**
 * 会话拆卸：per-user 缓存清理 / 登出 / 远端登出。
 *
 * <p>从 `stores/auth.ts` 抽出：只清会话与缓存，不参与登录；`onRemoteLogout` 的注册留在 store
 * （它需要一个稳定的 handler 引用）。</p>
 */
import type { Ref } from "vue";
import { clearLastLocation } from "../lib/lastLocation";
import { clearTabWorkspace } from "../lib/workspaceContext";
import { broadcastLogout } from "../services/authChannel";
import { clearAnonSessionId, logger } from "../lib/logger";
import { clearWorkspaceChatForUserSwitch } from "../features/workspace/chat/lifecycle";
import { useSessionStore } from "./session";
import { useConfigStore } from "./config";
import { useAgentStore } from "./agent";
import { usePolicyStore } from "./policy";
import { useCheckpointStore } from "./checkpoint";
import type { ApiWorkspace } from "../composables/api";
import type { User } from "../types";
import router from "../router";

interface AuthSessionContext {
    token: Ref<string | null>;
    refreshToken: Ref<string | null>;
    user: Ref<User | null>;
    workspace: Ref<ApiWorkspace | null>;
    error: Ref<string | null>;
    errorDetail: Ref<string | null>;
    lastError: Ref<{ code: string; retryAfterSeconds?: number } | null>;
    clearSelfPermissions: () => void;
}

export function useAuthSessionTeardown(ctx: AuthSessionContext) {
    const {
        token,
        refreshToken,
        user,
        workspace,
        error,
        errorDetail,
        lastError,
        clearSelfPermissions,
    } = ctx;

    function clearSessionCaches() {
        try {
            const sessionStore = useSessionStore();
            sessionStore.resetForUserSwitch();
        } catch {
            // Pinia not yet initialised — store will start fresh on next access.
        }
        try {
            clearWorkspaceChatForUserSwitch();
        } catch (cause) {
            logger.warn("Failed to clear Workspace Chat cache during user switch", {
                error: String(cause),
            });
            // Preserve the existing fail-soft auth lifecycle; the cleanup failure is logged.
        }
        try {
            const configStore = useConfigStore();
            configStore.clearForUserSwitch();
        } catch {
            // Pinia not yet initialised — store will start fresh on next access.
        }
        try {
            const agentStore = useAgentStore();
            agentStore.reset();
        } catch {
            // Pinia not yet initialised — store will start fresh on next access.
        }
        try {
            usePolicyStore().reset();
        } catch {
            // Pinia not yet initialised — store will start fresh on next access.
        }
        try {
            useCheckpointStore().clearForUserSwitch();
        } catch {
            // Pinia not yet initialised — store will start fresh on next access.
        }
    }

    function clearAuthState() {
        token.value = null;
        refreshToken.value = null;
        user.value = null;
        workspace.value = null;
        error.value = null;
        errorDetail.value = null;
        lastError.value = null;
        // Atom projection belongs to the signed-out subject.
        clearSelfPermissions();
        localStorage.removeItem("xihe-token");
        localStorage.removeItem("xihe-refresh-token");
        localStorage.removeItem("xihe-user");
        localStorage.removeItem("xihe:first-run-provider-setup");
        clearTabWorkspace();
        // 上一跳（跨 tab，localStorage）同批清 —— 登出换账号后绝不能把
        // 上一个账号的会话恢复回来（跨账号信息泄漏）。清理在 clearAuthState 内部，
        // logout / handleRemoteLogout / forceLogout 所有路径自动生效。
        clearLastLocation();
        // Logout: clear the anonymous telemetry session id.
        clearAnonSessionId();
        clearSessionCaches();
    }

    function logout() {
        clearAuthState();
        broadcastLogout();
    }

    function handleRemoteLogout() {
        clearAuthState();
        if (!["/login", "/register"].includes(window.location.pathname)) {
            router.push({ name: "login" });
        }
    }

    return { clearAuthState, clearSessionCaches, handleRemoteLogout, logout };
}
