import { computed, ref, watch, type Ref } from "vue";

type SseNoticeState = "limit" | "reconnecting" | "disconnected" | undefined;

/**
 * 壳级 SSE 横幅状态：订阅上限优先，其次区分「首连失败」与「连过又断」。
 * 传输生命周期仍由 workspaceConnection 拥有，这里只派生展示态。
 */
export function useAppShellSse(deps: {
    subscribed: Ref<boolean>;
    connected: Ref<boolean>;
    connecting: Ref<boolean>;
    error: Ref<unknown>;
    workspaceSseLimitActive: Ref<boolean>;
}) {
    /**
     * 首次订阅和“重连”不是同一件事：页面刚挂载时 leader 先进入 `acquiring`，
     * 此时还没有任何已建立的连接可“切换”。只在当前订阅周期内至少成功连过一次后，
     * 后续 `connecting` 才显示 reconnecting 横幅；首次连接失败仍由 disconnected 分支报告。
     */
    const hasConnectedForCurrentSubscription = ref(false);
    watch(
        () => [deps.subscribed.value, deps.connected.value] as const,
        ([subscribed, connected]) => {
            if (!subscribed) {
                hasConnectedForCurrentSubscription.value = false;
                return;
            }
            if (connected) {
                hasConnectedForCurrentSubscription.value = true;
            }
        },
        { immediate: true },
    );

    /**
     * task-1516：SSE 横幅**全页只渲染这一处**（页面内的同名横幅已删除）。
     * 三态都由 workspaceConnection 的发布读数 + 模块级 limit 标记派生：
     * - limit：订阅上限（429）优先，文案说清恢复方式；
     * - reconnecting：本订阅周期曾经连上过，现在又在连接；
     * - disconnected：首次连接失败，或曾经连上后断开；
     * - 无订阅方（环境/设置等页）不显示，避免把「本页没订阅」读成故障。
     */
    const sseNoticeState = computed<SseNoticeState>(() => {
        if (deps.subscribed.value && deps.workspaceSseLimitActive.value) return "limit";
        if (!deps.subscribed.value) return undefined;
        if (deps.connecting.value) {
            return hasConnectedForCurrentSubscription.value ? "reconnecting" : undefined;
        }
        if (!deps.connected.value) {
            return deps.error.value || hasConnectedForCurrentSubscription.value
                ? "disconnected"
                : undefined;
        }
        return undefined;
    });

    return { sseNoticeState };
}
