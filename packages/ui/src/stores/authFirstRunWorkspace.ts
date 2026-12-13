/**
 * 首运行（seed 未完成）工作区的**等待 / 落地 / 重试**。
 *
 * <p>从 `stores/auth.ts` 抽出：只读 workspace 与三个状态 ref，选择工作区通过注入的
 * `selectWorkspace` 回调（原实现在同一 factory 内，语义不变）。</p>
 */
import { api, request } from "../composables/api";
import { logger } from "../lib/logger";
import { clearTabWorkspace } from "../lib/workspaceContext";
import { i18n } from "../i18n";

import type { Ref } from "vue";
import type { ApiWorkspace } from "../composables/api";

interface FirstRunWorkspaceContext {
    workspace: Ref<ApiWorkspace | null>;
    workspaceSeedPending: Ref<boolean>;
    workspaceSeedError: Ref<string | null>;
    error: Ref<string | null>;
    errorDetail: Ref<string | null>;
    lastError: Ref<{ code: string; retryAfterSeconds?: number } | null>;
    selectWorkspace: (workspaceId: string) => Promise<ApiWorkspace>;
}

export function useFirstRunWorkspace(ctx: FirstRunWorkspaceContext) {
    const {
        workspace,
        workspaceSeedPending,
        workspaceSeedError,
        error,
        errorDetail,
        lastError,
        selectWorkspace,
    } = ctx;
    let firstRunWorkspaceWait: Promise<void> | null = null;

    function awaitFirstRunWorkspace(): Promise<void> {
        if (firstRunWorkspaceWait && workspaceSeedPending.value) return firstRunWorkspaceWait;
        const wait = waitForFirstRunWorkspace();
        firstRunWorkspaceWait = wait;
        return wait;
    }

    async function waitForFirstRunWorkspace(): Promise<void> {
        workspaceSeedPending.value = true;
        workspaceSeedError.value = null;
        const deadline = Date.now() + 15_000;
        let seedTerminalWithoutWorkspace = false;
        let seedTerminalFailure = false;
        try {
            while (Date.now() <= deadline) {
                const available = await api.listWorkspaces();
                if (available.length === 1) {
                    await selectWorkspace(available[0].id);
                    return;
                }
                if (available.length > 1) {
                    workspace.value = null;
                    clearTabWorkspace();
                    return;
                }
                const status = await request<{
                    pending?: boolean;
                    groups?: Record<string, { status?: string }>;
                }>("/auth/seed-status", { cache: "no-store" });
                const workspaceState = status.groups?.workspace?.status;
                if (workspaceState === "failed" || workspaceState === "skipped") {
                    seedTerminalFailure = true;
                    break;
                }
                if (status.pending === false) {
                    seedTerminalWithoutWorkspace = true;
                    break;
                }
                await new Promise((resolve) => setTimeout(resolve, 400));
            }
        } catch (cause) {
            logger.warn("Failed to wait for the first-run workspace", cause);
        } finally {
            workspaceSeedPending.value = false;
        }
        workspace.value = null;
        clearTabWorkspace();
        if (seedTerminalFailure || !seedTerminalWithoutWorkspace) {
            workspaceSeedError.value = i18n.global.t("onboarding.failed");
        }
    }

    function workspaceLandingFailed(): false {
        error.value = workspaceSeedError.value ?? i18n.global.t("onboarding.failed");
        errorDetail.value = null;
        lastError.value = { code: "WORKSPACE_SEED_FAILED" };
        return false;
    }

    async function retryFirstRunWorkspace(): Promise<boolean> {
        if (!workspaceSeedPending.value) {
            error.value = null;
            errorDetail.value = null;
            lastError.value = null;
        }
        await awaitFirstRunWorkspace();
        if (workspaceSeedError.value !== null) return workspaceLandingFailed();
        return true;
    }

    return { awaitFirstRunWorkspace, retryFirstRunWorkspace, workspaceLandingFailed };
}
