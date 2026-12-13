/**
 * 审批**状态谓词**：终态 / 可操作态。
 *
 * <p>从 `stores/agent.ts` 抽出：这两个判据是 tombstone 与「迟到的恢复事件能否复活卡面」两类
 * 逻辑的共同前提，放在一处才不会两处各写一套后漂移。判据原样搬家。</p>
 */
import type { ApprovalRequestState } from "../types";

/** 已终结（不再接受决定、也不该重开弹窗）。 */
export function isTerminalApprovalState(
    state: ApprovalRequestState | undefined,
): state is "approved" | "rejected" | "expired" {
    return state === "approved" || state === "rejected" || state === "expired";
}

/** 仍可操作（缺省 / 待决 / 派发未确认）。 */
export function isActionableApprovalState(state: ApprovalRequestState | undefined): boolean {
    return state === undefined || state === "pending" || state === "dispatch_unknown";
}
