import { onBeforeUnmount, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { useRouter } from "vue-router";
import { useTeamTasksStore } from "../../../../stores/teamTasks";
import { causeErrorToastText } from "../../../../lib/errorMessages";
import { chatSessionRoute } from "../sessionRoute";

/**
 * TeamBoard 只读板与来源深链。
 *
 * <p>只读：这里只有挂载、错误文案与两处纯读导航，零写面。</p>
 */
export function useChatTeamBoard(opts: { sessionId: () => string }) {
    const t = useT();
    const runtimeT = useRuntimeT();
    const router = useRouter();
    const teamTasksStore = useTeamTasksStore();

    teamTasksStore.configure({
        presentError: (cause) => causeErrorToastText(runtimeT, cause, t("teamBoard.errorTitle")),
    });
    watch(
        () => opts.sessionId(),
        (id) => teamTasksStore.attach(id),
        { immediate: true },
    );
    onBeforeUnmount(() => teamTasksStore.detach());

    /** 依赖任务跳转：任务是板内资产（非路由对象）⇒ 板内定位并强制展开目标行。 */
    const boardHighlightTaskId = ref<string | null>(null);
    function onBoardNavigate(taskId: string): void {
        boardHighlightTaskId.value = taskId;
    }
    async function onBoardRetry(): Promise<void> {
        await teamTasksStore.refresh();
    }
    /** steer 来源会话跳转：显式导航走 push（深链 /chat/:sessionId 是唯一事实）。 */
    async function onFollowUpNavigate(sessionId: string): Promise<void> {
        await router.push(chatSessionRoute(sessionId));
    }

    return {
        teamTasksStore,
        boardHighlightTaskId,
        onBoardNavigate,
        onBoardRetry,
        onFollowUpNavigate,
    };
}
