import { computed } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { logger } from "../../../lib/logger";
import { ApiError, api } from "../../../composables/api";
import { presentCauseError } from "../../../lib/errorMessages";
import type { AgentsPanelState } from "./agentsPanelState";

/**
 * 委派的子会话（只读）。
 *
 * <p>计数面不看可读性（否则少报）；内容面只给可读行 title。403 显式说「无权查看」，
 * 失败说「取不到」——都不许回落成 0。</p>
 */
export function useAgentsPanelSpawn(opts: { workspaceId: () => string; state: AgentsPanelState }) {
    const t = useT();
    const runtimeT = useRuntimeT();
    const { spawnPrincipalId, spawnSessions, spawnState, spawnError, spawnIncludeArchived } =
        opts.state;
    let spawnGeneration = 0;

    function toggleSpawnSessions(principalId: string): void {
        if (spawnPrincipalId.value === principalId) {
            spawnPrincipalId.value = null;
            spawnSessions.value = null;
            spawnState.value = "idle";
            spawnGeneration += 1;
            return;
        }
        spawnPrincipalId.value = principalId;
        spawnSessions.value = null;
        spawnIncludeArchived.value = false;
        void loadSpawnSessions(principalId);
    }

    async function loadSpawnSessions(principalId: string): Promise<void> {
        const generation = ++spawnGeneration;
        spawnState.value = "loading";
        spawnError.value = "";
        try {
            const result = await api.listWorkspaceAgentSpawnSessions(
                opts.workspaceId(),
                principalId,
                { includeArchived: spawnIncludeArchived.value },
            );
            if (generation !== spawnGeneration || spawnPrincipalId.value !== principalId) return;
            spawnSessions.value = result;
            spawnState.value = "ready";
        } catch (cause) {
            if (generation !== spawnGeneration || spawnPrincipalId.value !== principalId) return;
            spawnSessions.value = null;
            // 403 是权限面的结论：说「无权查看」，绝不说「0 个」。
            if (cause instanceof ApiError && cause.problem.status === 403) {
                spawnState.value = "forbidden";
                return;
            }
            spawnState.value = "failed";
            spawnError.value = presentCauseError(
                runtimeT,
                cause,
                t("workspace.agentDelegatedUnavailable"),
            ).copy;
            logger.warn("[agents] delegated child sessions load failed", {
                principalId,
                cause,
            });
        }
    }

    function toggleSpawnArchived(principalId: string): void {
        spawnIncludeArchived.value = !spawnIncludeArchived.value;
        void loadSpawnSessions(principalId);
    }

    /** 折叠态摘要：只显示**已读到**的数字，没读过就留空（不编 0）。 */
    function spawnSummary(principalId: string): string {
        if (spawnPrincipalId.value !== principalId || !spawnSessions.value) return "";
        return t("workspace.agentDelegatedCount", { count: spawnSessions.value.counts.all });
    }

    /** 有读不到的行 ⇒ 明写「只显示数量」，而不是让列表看起来"只有这些"。 */
    const spawnHasRedacted = computed<boolean>(() =>
        (spawnSessions.value?.sessions ?? []).some((row) => !row.readable),
    );

    return {
        toggleSpawnSessions,
        loadSpawnSessions,
        toggleSpawnArchived,
        spawnSummary,
        spawnHasRedacted,
    };
}
