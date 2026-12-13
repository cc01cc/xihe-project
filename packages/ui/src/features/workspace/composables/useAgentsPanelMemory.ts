import { computed } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import {
    mergeMemoryEnabled,
    readMemoryEnabled,
    readMemoryTypesMissing,
} from "../components/memoryPolicy";
import { logger } from "../../../lib/logger";
import {
    ApiError,
    api,
    type WorkspaceAgentBinding,
    type WorkspaceAgentMemory,
} from "../../../composables/api";
import { causeErrorToastText, withErrorCode } from "../../../lib/errorMessages";
import type { AgentsPanelState } from "./agentsPanelState";
import {
    parseMyMemoryExport,
    type MyMemoryExport,
    type MyMemoryRow,
} from "../components/agentMemoryPartitions";

/**
 * 记忆区（只读 + 写入面）与「启用记忆」开关。
 */
export function useAgentsPanelMemory(opts: { workspaceId: () => string; state: AgentsPanelState }) {
    const t = useT();
    const {
        agents,
        memoryPrincipalId,
        memories,
        memoryState,
        memoryError,
        memoryCreateOpen,
        memoryCreateContent,
        memoryCreatePinned,
        memoryEditingId,
        memoryEditContent,
        memoryEditPinned,
        memoryPendingArchiveId,
        memoryWriteBusy,
        memoryActionError,
        memoryToggleBusy,
        memoryToggleError,
        showArchivedMemories,
        archiveStatusSupported,
        myMemories,
        myMemoryExport,
        myMemoryState,
        myMemoryError,
        myMemoryBusyId,
        myMemoryActionError,
        myMemoryExportBusy,
    } = opts.state;
    let memoryRequestGeneration = 0;

    /** 当前展开主体（用于「启用记忆」开关与「显示已归档」）。 */
    const memoryAgent = computed<WorkspaceAgentBinding | null>(
        () => agents.value.find((entry) => entry.principalId === memoryPrincipalId.value) ?? null,
    );

    /**
     * 记忆是否注入上下文：判据在 `memoryPolicy.ts#readMemoryEnabled`（**只有 `enabled === true`
     * 才算开**，`null` = 契约明写的 "memory off"）。
     */
    const memoryEnabled = computed<boolean>(() =>
        readMemoryEnabled(memoryAgent.value?.contextPolicy ?? null),
    );
    /** 开着但 `types` 为空：契约说这不写入 ⇒ 照实提示，不把开关画成"关"。 */
    const memoryTypesMissing = computed<boolean>(() =>
        readMemoryTypesMissing(memoryAgent.value?.contextPolicy ?? null),
    );

    function clearMemoryWriteDrafts() {
        memoryCreateOpen.value = false;
        memoryCreateContent.value = "";
        memoryCreatePinned.value = false;
        memoryEditingId.value = null;
        memoryEditContent.value = "";
        memoryEditPinned.value = false;
        memoryPendingArchiveId.value = null;
        memoryActionError.value = "";
    }

    function resetMemoryPanel() {
        memoryRequestGeneration += 1;
        memoryPrincipalId.value = null;
        memories.value = [];
        memoryState.value = "idle";
        memoryError.value = "";
        myMemories.value = [];
        myMemoryExport.value = null;
        myMemoryState.value = "idle";
        myMemoryError.value = "";
        myMemoryBusyId.value = null;
        myMemoryActionError.value = "";
        myMemoryExportBusy.value = false;
        clearMemoryWriteDrafts();
    }

    /**
     * `GET /agent-principals/{principalId}/memories/export` is subject-scoped, not
     * principal-scoped. CP deliberately does not partition that export by `principalId`, so the
     * panel shows the returned owner metadata and never re-labels rows as this agent's memory.
     */
    async function loadMyMemories(): Promise<void> {
        if (myMemoryState.value === "loading") return;
        const targetPrincipal = memoryPrincipalId.value;
        if (!targetPrincipal) return;
        myMemoryState.value = "loading";
        myMemoryError.value = "";
        myMemoryActionError.value = "";
        try {
            const bundle = parseMyMemoryExport(await api.exportMyAgentMemories(targetPrincipal));
            myMemoryExport.value = bundle;
            myMemories.value = bundle.memories;
            myMemoryState.value = "ready";
        } catch (cause) {
            logger.warn("Load own agent memories failed", cause);
            myMemoryExport.value = null;
            myMemories.value = [];
            myMemoryError.value =
                cause instanceof ApiError && cause.problem.status === 403
                    ? withErrorCode(t("workspace.agentMemoryMineForbidden"), cause.problem.code)
                    : causeErrorToastText(
                          widenTranslate(t),
                          cause,
                          t("workspace.agentMemoryMineLoadFailed"),
                      );
            myMemoryState.value = "failed";
        }
    }

    async function exportMyMemories(): Promise<MyMemoryExport | null> {
        const targetPrincipal = memoryPrincipalId.value;
        if (!targetPrincipal || myMemoryExportBusy.value) return null;
        myMemoryExportBusy.value = true;
        myMemoryActionError.value = "";
        try {
            const bundle = parseMyMemoryExport(await api.exportMyAgentMemories(targetPrincipal));
            myMemoryExport.value = bundle;
            myMemories.value = bundle.memories;
            myMemoryState.value = "ready";
            return bundle;
        } catch (cause) {
            logger.warn("Export own agent memories failed", cause);
            myMemoryActionError.value = causeErrorToastText(
                widenTranslate(t),
                cause,
                t("workspace.agentMemoryMineExportFailed"),
            );
            return null;
        } finally {
            myMemoryExportBusy.value = false;
        }
    }

    async function requestDeleteMyMemory(memoryId: string): Promise<void> {
        myMemoryActionError.value = "";
        myMemoryBusyId.value = null;
        if (!memoryId) return;
    }

    function cancelDeleteMyMemory(): void {
        myMemoryActionError.value = "";
    }

    async function confirmDeleteMyMemory(memoryId: string): Promise<MyMemoryRow | null> {
        const targetPrincipal = memoryPrincipalId.value;
        if (!targetPrincipal || !memoryId || myMemoryBusyId.value !== null) return null;
        myMemoryBusyId.value = memoryId;
        myMemoryActionError.value = "";
        try {
            await api.deleteMyAgentMemory(targetPrincipal, memoryId);
            const removed = myMemories.value.find((row) => row.id === memoryId) ?? null;
            myMemories.value = myMemories.value.filter((row) => row.id !== memoryId);
            return removed;
        } catch (cause) {
            logger.warn("Delete own agent memory failed", cause);
            myMemoryActionError.value =
                cause instanceof ApiError && cause.problem.status === 404
                    ? withErrorCode(t("workspace.agentMemoryMineDeleteMissing"), cause.problem.code)
                    : causeErrorToastText(
                          widenTranslate(t),
                          cause,
                          t("workspace.agentMemoryMineDeleteFailed"),
                      );
            return null;
        } finally {
            myMemoryBusyId.value = null;
        }
    }

    /** 来源 chip：只有 CP 透出受支持的 `origin` 才渲染（缺字段不显示、不猜默认）。 */
    function memoryOriginLabel(origin: WorkspaceAgentMemory["origin"]): string {
        return origin === "run"
            ? t("workspace.agentMemoryOriginRun")
            : t("workspace.agentMemoryOriginManual");
    }

    async function loadMemories(principalId: string) {
        const generation = ++memoryRequestGeneration;
        memoryState.value = "loading";
        memoryError.value = "";
        const status = showArchivedMemories.value ? "all" : undefined;
        try {
            const rows = status
                ? await api.getWorkspaceAgentMemories(principalId, opts.workspaceId(), status)
                : await api.getWorkspaceAgentMemories(principalId, opts.workspaceId());
            if (generation !== memoryRequestGeneration) return;
            // CP 未支持归档参数时会 400/404；那不是"列表坏了"，而是降级为只读 active。
            if (status) archiveStatusSupported.value = true;
            memories.value = rows;
            memoryState.value = "ready";
        } catch (cause) {
            if (generation !== memoryRequestGeneration) return;
            if (status && cause instanceof ApiError) {
                archiveStatusSupported.value = false;
                showArchivedMemories.value = false;
                void loadMemories(principalId);
                return;
            }
            logger.warn("Load agent memories failed", cause);
            memoryError.value =
                cause instanceof ApiError && cause.problem.code === "AGENT_PRINCIPAL_NOT_FOUND"
                    ? withErrorCode(t("workspace.agentMemoryNotFound"), cause.problem.code)
                    : causeErrorToastText(
                          widenTranslate(t),
                          cause,
                          t("workspace.agentMemoryLoadFailed"),
                      );
            memoryState.value = "failed";
        }
    }

    /** 「显示已归档」：切到 all（含已归档），关回 active。 */
    function toggleShowArchived(agent: WorkspaceAgentBinding) {
        if (!archiveStatusSupported.value) return;
        showArchivedMemories.value = !showArchivedMemories.value;
        void loadMemories(agent.principalId);
    }

    function toggleMemories(agent: WorkspaceAgentBinding) {
        if (memoryPrincipalId.value === agent.principalId) {
            resetMemoryPanel();
            return;
        }
        resetMemoryPanel();
        memoryPrincipalId.value = agent.principalId;
        void loadMemories(agent.principalId);
    }

    /**
     * 「启用记忆」开关：`PATCH /agent-principals/{id}` 的 `contextPolicy` 是**整对象替换**，
     * 所以先与现值合并再回写；失败时保持原状态并就地报错。
     */
    async function toggleMemoryEnabled(agent: WorkspaceAgentBinding, next: boolean) {
        if (memoryToggleBusy.value) return;
        memoryToggleBusy.value = true;
        memoryToggleError.value = "";
        try {
            const merged = mergeMemoryEnabled(agent.contextPolicy ?? null, next);
            await api.updateAgentPrincipalContextPolicy(agent.principalId, merged);
            // 不可变更新（不就地改写 store / 测试夹具交来的对象）。
            const index = agents.value.findIndex(
                (entry) => entry.principalId === agent.principalId,
            );
            if (index >= 0) {
                const nextAgents = [...agents.value];
                nextAgents[index] = { ...agents.value[index]!, contextPolicy: merged };
                agents.value = nextAgents;
            }
        } catch (cause) {
            logger.warn("Toggle agent memory failed", cause);
            memoryToggleError.value = causeErrorToastText(
                widenTranslate(t),
                cause,
                t("workspace.agentMemoryToggleFailed"),
            );
        } finally {
            memoryToggleBusy.value = false;
        }
    }

    function memoryFailureCopy(cause: unknown): string {
        if (cause instanceof ApiError) {
            const code = cause.problem.code;
            if (code === "MEMORY_WRITE_FORBIDDEN" || code === "FORBIDDEN") {
                return withErrorCode(t("workspace.agentMemoryWriteForbidden"), code);
            }
            if (code === "AGENT_PRINCIPAL_NOT_FOUND") {
                return withErrorCode(t("workspace.agentMemoryNotFound"), code);
            }
            logger.warn("Agent memory write failed", cause);
            return withErrorCode(t("workspace.agentMemoryWriteFailed"), code);
        }
        return t("workspace.agentMemoryWriteFailed");
    }

    function openMemoryCreate() {
        memoryActionError.value = "";
        memoryEditingId.value = null;
        memoryPendingArchiveId.value = null;
        memoryCreateOpen.value = true;
    }

    function cancelMemoryCreate() {
        memoryCreateOpen.value = false;
        memoryCreateContent.value = "";
        memoryCreatePinned.value = false;
        memoryActionError.value = "";
    }

    async function submitMemoryCreate(principalId: string) {
        if (memoryWriteBusy.value || !memoryCreateContent.value.trim()) return;
        memoryWriteBusy.value = true;
        memoryActionError.value = "";
        try {
            await api.createAgentMemory(principalId, opts.workspaceId(), {
                content: memoryCreateContent.value.trim(),
                pinned: memoryCreatePinned.value,
            });
            cancelMemoryCreate();
            await loadMemories(principalId);
        } catch (cause) {
            memoryActionError.value = memoryFailureCopy(cause);
        } finally {
            memoryWriteBusy.value = false;
        }
    }

    function startEditMemory(memory: WorkspaceAgentMemory) {
        memoryActionError.value = "";
        memoryCreateOpen.value = false;
        memoryPendingArchiveId.value = null;
        memoryEditingId.value = memory.id;
        memoryEditContent.value = memory.content;
        memoryEditPinned.value = memory.pinned;
    }

    function cancelEditMemory() {
        memoryEditingId.value = null;
        memoryEditContent.value = "";
        memoryActionError.value = "";
    }

    async function saveEditMemory(principalId: string, memoryId: string) {
        if (memoryWriteBusy.value || !memoryEditContent.value.trim()) return;
        memoryWriteBusy.value = true;
        memoryActionError.value = "";
        try {
            await api.updateAgentMemory(principalId, opts.workspaceId(), {
                memoryId,
                input: {
                    content: memoryEditContent.value.trim(),
                    pinned: memoryEditPinned.value,
                },
            });
            cancelEditMemory();
            await loadMemories(principalId);
        } catch (cause) {
            memoryActionError.value = memoryFailureCopy(cause);
        } finally {
            memoryWriteBusy.value = false;
        }
    }

    function requestArchiveMemory(memoryId: string) {
        memoryActionError.value = "";
        memoryCreateOpen.value = false;
        memoryEditingId.value = null;
        memoryPendingArchiveId.value = memoryId;
    }

    function cancelArchiveMemory() {
        memoryPendingArchiveId.value = null;
        memoryActionError.value = "";
    }

    /** 归档 = 软删（CP 侧 `status=retired`）；界面不出现"永久删除"字样。 */
    async function confirmArchiveMemory(principalId: string, memoryId: string) {
        if (memoryWriteBusy.value) return;
        memoryWriteBusy.value = true;
        memoryActionError.value = "";
        try {
            await api.deleteAgentMemory(principalId, opts.workspaceId(), memoryId);
            memoryPendingArchiveId.value = null;
            await loadMemories(principalId);
        } catch (cause) {
            memoryActionError.value = memoryFailureCopy(cause);
        } finally {
            memoryWriteBusy.value = false;
        }
    }

    return {
        memoryAgent,
        memoryEnabled,
        memoryTypesMissing,
        resetMemoryPanel,
        memoryOriginLabel,
        loadMemories,
        toggleShowArchived,
        toggleMemories,
        toggleMemoryEnabled,
        openMemoryCreate,
        cancelMemoryCreate,
        submitMemoryCreate,
        startEditMemory,
        cancelEditMemory,
        saveEditMemory,
        requestArchiveMemory,
        cancelArchiveMemory,
        confirmArchiveMemory,
        loadMyMemories,
        exportMyMemories,
        requestDeleteMyMemory,
        cancelDeleteMyMemory,
        confirmDeleteMyMemory,
    };
}
