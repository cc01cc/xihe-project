/**
 * composer 的斜杠命令执行：`/help` 本地面板、`/clear` 清稿、`/export` 下载、`/compact` 压缩。
 * 来源：InputArea.vue（task-1584 结构拆分，命令分派与错误文案原样搬迁，无行为变更）。
 */
import type { Ref } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { api } from "../../../../../composables/api";
import { causeErrorToastText } from "../../../../../lib/errorMessages";
import { logger } from "../../../../../lib/logger";
import { commandReasonKey, type SlashCommand } from "../../composables/useSessionCommands";
import { useChatStore } from "../../stores/chat";

export function useComposerCommands(deps: {
    sessionId: () => string;
    input: Ref<string>;
    showHelpPanel: Ref<boolean>;
    closeTriggerMenu: () => void;
    clearDraft: () => void;
}) {
    const { t } = useI18n();
    const chatStore = useChatStore();

    /**
     * `/export` filename: prefer the server's `Content-Disposition`, fall back to the stable session
     * name. The server value is treated as untrusted text — only its basename is used.
     */
    function exportFileName(contentDisposition: string | null): string {
        const fallback = `session-${deps.sessionId()}.md`;
        const match = contentDisposition?.match(/filename\*?=(?:UTF-8''|")?([^";]+)"?/i);
        const raw = match?.[1]?.trim();
        if (!raw) return fallback;
        let decoded = raw;
        try {
            decoded = decodeURIComponent(raw);
        } catch (error) {
            logger.debug("Content-Disposition filename is not percent-encoded; using it verbatim", {
                error: error instanceof Error ? error.message : String(error),
            });
        }
        const base = decoded.split(/[\\/]/).pop()?.trim();
        return base || fallback;
    }

    function logCommandFailure(
        context: { command: string; sessionId: string },
        error: unknown,
    ): void {
        logger.warn("Slash command failed", {
            ...context,
            error: error instanceof Error ? error.message : String(error),
        });
    }

    /**
     * PLAN-0635 M3: `/export` = a real download. The registry decides whether the command may run;
     * the artifact itself comes from `GET /sessions/{id}/export?branchId=` as `text/markdown`.
     */
    async function downloadSessionExport(): Promise<void> {
        const branchId = chatStore.getSelectedBranchId(deps.sessionId());
        if (!branchId) {
            toast.error(t("chat.commands.branchUnavailable"));
            return;
        }
        let objectUrl: string | null = null;
        try {
            const response = await api.exportSession(deps.sessionId(), branchId);
            const blob = await response.blob();
            objectUrl = URL.createObjectURL(blob);
            const anchor = document.createElement("a");
            anchor.href = objectUrl;
            anchor.download = exportFileName(response.headers.get("content-disposition"));
            anchor.rel = "noopener";
            document.body.appendChild(anchor);
            anchor.click();
            anchor.remove();
        } catch (error) {
            logCommandFailure({ command: "/export", sessionId: deps.sessionId() }, error);
            // task-755：本地化文案 + 稳定错误码；英文 detail 只留在 logCommandFailure 的诊断记录里。
            toast.error(causeErrorToastText(t, error, t("chat.commands.failed")));
        } finally {
            // The click has already handed the blob to the browser; a leaked object URL would pin the
            // whole session export in memory.
            if (objectUrl) URL.revokeObjectURL(objectUrl);
        }
    }

    /** PLAN-0635 M3: `/compact` reuses the existing manual-compaction endpoint (body needs `branchId`). */
    async function compactSessionContext(): Promise<void> {
        const branchId = chatStore.getSelectedBranchId(deps.sessionId());
        if (!branchId) {
            toast.error(t("chat.commands.branchUnavailable"));
            return;
        }
        try {
            await api.compactSession(deps.sessionId(), branchId);
            toast.success(t("chat.commands.compacted"));
        } catch (error) {
            logCommandFailure({ command: "/compact", sessionId: deps.sessionId() }, error);
            toast.error(t("chat.commands.failed"));
        }
    }

    /**
     * A slash command never becomes a chat message. Selecting one either runs a browser/server action
     * or opens the help panel; an unavailable command is refused with its localized reason (it is still
     * listed — hiding it would hide the capability itself).
     */
    async function executeSlash(cmd: SlashCommand): Promise<void> {
        deps.closeTriggerMenu();
        deps.showHelpPanel.value = false;
        deps.input.value = "";
        if (cmd.disabled) {
            toast.error(t(commandReasonKey(cmd.reason)));
            return;
        }
        if (cmd.key === "/help") {
            deps.showHelpPanel.value = true;
            return;
        }
        // `/clear` = clear the draft (input + pending attachments) and send nothing.
        if (cmd.key === "/clear") {
            deps.clearDraft();
            return;
        }
        if (cmd.key === "/export") {
            await downloadSessionExport();
            return;
        }
        if (cmd.key === "/compact") {
            await compactSessionContext();
            return;
        }
        // A command the registry knows but this UI does not implement yet: say so instead of doing
        // nothing silently (or sending the literal text to the model).
        toast.error(t("chat.commands.unknown"));
    }

    return { executeSlash };
}
