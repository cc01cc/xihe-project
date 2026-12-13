/**
 * 外壳分栏（导航面板 / 主栏）的**宽度换算**：测量宽 → 百分比、约束用估算宽。
 *
 * <p>从 `AppLayout.vue` 抽出。判据原样搬家：自适应分栏在首帧还没有 RO 测量值时用估算宽，
 * 约束求值则**恒用估算宽**，避免一两个像素的测量差触发二次约束。</p>
 */
import {
    GLOBAL_RAIL_OPEN_WIDTH_MAX,
    GLOBAL_RAIL_OPEN_WIDTH_MIN,
} from "../components/sidebar/globalRailState";
import { RAIL_WIDTH } from "../composables/useWorkspaceLayout";

/** 视口算不出可用宽时的兜底（与外壳 splitter 的默认设计宽一致）。 */
const SHELL_SPLITTER_FALLBACK_WIDTH = 1536;

export interface ShellSplitterMetricsInput {
    /** 当前测量到的分栏宽（0 = 还没测到）。 */
    measuredWidth: () => number;
    /** 窗口逻辑宽（`useWindowSize`）。 */
    viewportWidth: () => number;
    /** 全局轨状态（收起时按 RAIL_WIDTH 算）。 */
    rail: () => { open: boolean; width: number };
}

export function createShellSplitterMetrics(input: ShellSplitterMetricsInput) {
    function estimated(): number {
        const railState = input.rail();
        const railWidth = railState.open
            ? Math.min(
                  GLOBAL_RAIL_OPEN_WIDTH_MAX,
                  Math.max(GLOBAL_RAIL_OPEN_WIDTH_MIN, railState.width),
              )
            : RAIL_WIDTH;
        const layoutViewportWidth =
            typeof document !== "undefined" && document.documentElement.clientWidth > 0
                ? document.documentElement.clientWidth
                : input.viewportWidth();
        const fromViewport = layoutViewportWidth - railWidth;
        return fromViewport > 0 ? fromViewport : SHELL_SPLITTER_FALLBACK_WIDTH;
    }

    function current(): number {
        const measured = input.measuredWidth();
        return measured > 0 ? measured : estimated();
    }

    function panelPercentOf(px: number): number {
        return Math.min(100, Math.max(0, (px / current()) * 100));
    }

    function panelPxOf(percent: number): number {
        return (percent / 100) * current();
    }

    /** 约束百分比使用与 RO 解耦的估算宽，避免一两个像素的测量差触发二次约束求值。 */
    function constraintPercentOf(px: number): number {
        return Math.min(100, Math.max(0, (px / estimated()) * 100));
    }

    return { estimated, current, panelPercentOf, panelPxOf, constraintPercentOf };
}
