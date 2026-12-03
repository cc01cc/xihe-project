/**
 * PLAN-0688 T1.3: shared status vocabulary and duration formatting for tool-call
 * cards. The dedicated cards consume it through `toolCallVisual.vue`; the generic
 * fallback consumes it directly, so a wire-status/tone change is one edit, not
 * one copy per card.
 */
import type { MotionState } from "../../../../components/MotionStateIcon.vue";
import { computed, onBeforeUnmount, ref, watch, type ComputedRef } from "vue";

/**
 * task-86（2026-11-17）：色阶按「本行卡片真实最差底面」取值，不是按名义美观。
 *
 * 判据底面 = ProcessRow 所在容器的合成底面（`bg-muted/20` 叠在助手气泡 `bg-muted` 上）。
 * 判据 = WCAG 2.2 SC 1.4.3 正文 4.5:1（DEV-011:196）。
 *
 * **本注释不复制读数**（`D-1767`：一个数若没有会跟着它改的机器判据，就该改成指针）。
 * 取值依据见证据包 `internal/A03-xihe/evidence/2026-11-17-ui-contrast-probe/`：
 * 其 §「逐层 over() 合成」给了合成口径与 token 级校准，复算按同一口径即可。
 * 要核对本文件这几档的实际比值，跑该口径的探针读 `badCount` / `worst`，不要抄这里。
 *
 * 只下沉明度、不动色相与色名族：语义（pending 琥珀 / done 绿 / failed 红 / running 蓝）不变。
 */
const statusTones: Record<string, string> = {
    // dark 档是**必需**的一对，不是顺手补的：浅色档在暗底上必然掉下来（实测掉到 2.x，
    // 读数按上面证据包的口径复算，此处不复制）。两档用同一判据，只是底面换成 dark 主题，
    // 即同一个「逐层 over()」口径跑两遍。
    pending: "text-amber-800 dark:text-amber-300",
    running: "text-blue-700 dark:text-blue-300",
    completed: "text-green-800 dark:text-green-300",
    failed: "text-red-700 dark:text-red-300",
    cancelled: "text-muted-foreground",
    approved: "text-green-800 dark:text-green-300",
    rejected: "text-red-700 dark:text-red-300",
};

export function toolStatusTone(status: string): string {
    return statusTones[status] ?? "text-muted-foreground";
}

/** One status-to-motion mapping for process rows and tool cards. */
export function toolStatusMotion(status: string): MotionState {
    switch (status) {
        case "thinking":
            return "thinking";
        case "pending":
            return "pending";
        case "running":
            return "running";
        case "completed":
        case "approved":
            return "completed";
        case "failed":
        case "rejected":
            return "failed";
        case "cancelled":
            return "cancelled";
        default:
            return "pending";
    }
}

export function formatToolDuration(startedAt?: string, completedAt?: string): string | null {
    if (!startedAt || !completedAt) return null;
    const ms = new Date(completedAt).getTime() - new Date(startedAt).getTime();
    if (ms < 1000) return `${ms}ms`;
    return `${(ms / 1000).toFixed(1)}s`;
}

/**
 * A running tool keeps its own one-second clock. Completed rows use the durable
 * terminal timestamp and never keep a timer alive.
 */
export function useToolElapsed(toolCall: {
    status: string;
    startedAt?: string;
    completedAt?: string;
}): ComputedRef<string | null> {
    const now = ref(Date.now());
    let timer: (ReturnType<typeof setInterval> & { unref?: () => void }) | null = null;

    function stop(): void {
        if (timer) clearInterval(timer);
        timer = null;
    }

    function sync(): void {
        stop();
        if (toolCall.status !== "running" || toolCall.completedAt) return;
        now.value = Date.now();
        timer = setInterval(() => {
            now.value = Date.now();
        }, 1000);
        timer.unref?.();
    }

    watch(() => [toolCall.status, toolCall.completedAt], sync, { immediate: true });
    onBeforeUnmount(stop);

    return computed(() =>
        formatToolDuration(
            toolCall.startedAt,
            toolCall.completedAt ??
                (toolCall.status === "running" ? new Date(now.value).toISOString() : undefined),
        ),
    );
}
