import { computed, ref } from "vue";
import { defineStore } from "pinia";
import { api } from "../composables/api";
import { logger } from "../lib/logger";

/**
 * task-1516：CP 连接态的**只读探针**（`GET /api/v1/health`）。
 *
 * <p>为什么独立于 `workspaceConnection`：那个 store 表达的是「本页文件事件 SSE」，
 * 而用户要的是「CP 本身是否可达」。两者会同时存在且不必相等 —— 重启前旧标签页的 SSE
 * 已死、CP 却是 200，正是本次用户走查的场景。</p>
 *
 * <p>探针只回答**可达性**：间隔 15s、请求 5s 超时、`inFlight` 去重；页面不可见时跳过
 * 自动 tick（用户回来时手动重试或下一个 tick 会补）。它不参与任何鉴权/数据请求，
 * 也不阻断路由与页签切换。</p>
 */

export type CpConnectionState = "unknown" | "connected" | "connecting" | "disconnected";

export const CP_HEALTH_POLL_MS = 15_000;
export const CP_HEALTH_TIMEOUT_MS = 5_000;
/** 相对时间的刷新节拍：只影响「最近成功 x 分钟前」的显示。 */
export const CP_CLOCK_TICK_MS = 30_000;

export const useCpConnectionStore = defineStore("cpConnection", () => {
    const state = ref<CpConnectionState>("unknown");
    const lastSuccessAt = ref<number | null>(null);
    const lastError = ref<string | null>(null);
    /** 驱动相对时间文案的时钟；组件只读，不在渲染里 `Date.now()`。 */
    const now = ref(Date.now());

    let pollTimer: ReturnType<typeof setInterval> | null = null;
    let clockTimer: ReturnType<typeof setInterval> | null = null;
    let inFlight: Promise<void> | null = null;
    let started = false;

    const isConnected = computed(() => state.value === "connected");
    const isDisconnected = computed(() => state.value === "disconnected");
    /** 最近成功距今毫秒；从未成功过为 `null`。 */
    const sinceLastSuccessMs = computed(() =>
        lastSuccessAt.value === null ? null : Math.max(0, now.value - lastSuccessAt.value),
    );

    async function probe(showConnecting: boolean): Promise<void> {
        if (inFlight) return inFlight;
        if (showConnecting) state.value = "connecting";
        let timeout: ReturnType<typeof setTimeout> | null = null;
        const timedOut = new Promise<never>((_, reject) => {
            timeout = setTimeout(
                () => reject(new Error("cp health probe timed out")),
                CP_HEALTH_TIMEOUT_MS,
            );
        });
        inFlight = (async () => {
            try {
                await Promise.race([api.getHealth(), timedOut]);
                state.value = "connected";
                lastSuccessAt.value = Date.now();
                lastError.value = null;
            } catch (cause) {
                const wasDisconnected = state.value === "disconnected";
                state.value = "disconnected";
                lastError.value = cause instanceof Error ? cause.message : String(cause);
                if (!wasDisconnected) {
                    logger.warn("cp_health_probe_failed", { error: lastError.value });
                }
            } finally {
                if (timeout) clearTimeout(timeout);
                now.value = Date.now();
                inFlight = null;
            }
        })();
        return inFlight;
    }

    /** 手动重试（状态条点击 / 断开后的显式动作）。 */
    function retry(): Promise<void> {
        return probe(true);
    }

    function start(): void {
        if (started) return;
        started = true;
        void probe(true);
        pollTimer = setInterval(() => {
            if (typeof document !== "undefined" && document.visibilityState !== "visible") return;
            // 后台轮询不把「已连接」闪成「重连中」：只有首次/手动重试才展示 connecting。
            void probe(state.value !== "connected");
        }, CP_HEALTH_POLL_MS);
        clockTimer = setInterval(() => {
            now.value = Date.now();
        }, CP_CLOCK_TICK_MS);
    }

    function stop(): void {
        started = false;
        if (pollTimer) clearInterval(pollTimer);
        if (clockTimer) clearInterval(clockTimer);
        pollTimer = null;
        clockTimer = null;
    }

    return {
        state,
        lastSuccessAt,
        lastError,
        now,
        isConnected,
        isDisconnected,
        sinceLastSuccessMs,
        probe,
        retry,
        start,
        stop,
    };
});
