import { ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { toast } from "vue-sonner";
import { useAuthStore } from "../../../../stores/auth";
import { useCheckpointStore } from "../../../../stores/checkpoint";
import { api } from "../../../../composables/api";
import { logger } from "../../../../lib/logger";
import { presentCauseError } from "../../../../lib/errorMessages";
import type { CheckpointResult } from "../../../../types";

/**
 * workspace slice restore flow（preview → execute → result）。
 *
 * <p>入口在消息旁，对话框统一挂在这里，所以每个 chat 面（chat view、workspace chat、
 * mobile sheet）拿到同一条流程。</p>
 */
export function useChatRevert(opts: { sessionId: () => string }) {
    const t = useT();
    const runtimeT = useRuntimeT();
    const authStore = useAuthStore();
    const checkpointStore = useCheckpointStore();

    const revertPreviewSliceRef = ref<string | null>(null);
    const revertBusy = ref(false);
    const revertError = ref<string | null>(null);
    const revertResult = ref<CheckpointResult | null>(null);

    function openRevertPreview(sliceRef: string) {
        revertResult.value = null;
        revertError.value = null;
        revertPreviewSliceRef.value = sliceRef;
    }

    function closeRevertPreview() {
        if (revertBusy.value) return;
        revertPreviewSliceRef.value = null;
        revertError.value = null;
    }

    async function confirmRevert(
        acknowledgeTypeChanges: string[],
        acknowledgeNestedRepos: string[] = [],
        force = false,
    ) {
        const sliceRef = revertPreviewSliceRef.value,
            sessionId = opts.sessionId();
        const workspaceId = authStore.currentWorkspaceId;
        if (!sliceRef || !workspaceId || revertBusy.value) return;
        revertBusy.value = true;
        revertError.value = null;
        try {
            const result = await api.executeWorkspaceCheckpointRevert(workspaceId, {
                sliceRef,
                acknowledgeTypeChanges,
                acknowledgeNestedRepos,
                force,
            });
            // A session switch while the request was in flight drops the continuation.
            if (opts.sessionId() !== sessionId || authStore.currentWorkspaceId !== workspaceId) {
                return;
            }
            // Refresh the durable workspace projection after the result is shown.
            void checkpointStore.fetchWorkspaceCheckpoints(workspaceId, { force: true });
            revertPreviewSliceRef.value = null;
            revertResult.value = result;
            const counts = result.counts;
            if (counts && counts.failed > 0) {
                toast.warning(t("chat.checkpointRevertPartial"));
            } else {
                toast.success(t("chat.checkpointRevertDone"));
            }
        } catch (cause) {
            if (opts.sessionId() !== sessionId || authStore.currentWorkspaceId !== workspaceId) {
                return;
            }
            revertError.value = presentCauseError(
                runtimeT,
                cause,
                t("chat.checkpointRevertFailed"),
            ).copy;
            logger.warn("Failed to execute workspace checkpoint restore", cause);
        } finally {
            revertBusy.value = false;
        }
    }

    function retryRevert(sliceRef: string) {
        revertResult.value = null;
        revertError.value = null;
        revertPreviewSliceRef.value = sliceRef;
    }

    function closeRevertResult() {
        revertResult.value = null;
    }

    watch(
        () => opts.sessionId(),
        () => {
            revertPreviewSliceRef.value = null;
            revertResult.value = null;
            revertError.value = null;
            revertBusy.value = false;
        },
    );

    return {
        revertPreviewSliceRef,
        revertBusy,
        revertError,
        revertResult,
        openRevertPreview,
        closeRevertPreview,
        confirmRevert,
        retryRevert,
        closeRevertResult,
    };
}
