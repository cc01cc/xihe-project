/**
 * 审批**代际（epoch）**账本：会话级 + 全局两级计数器。
 *
 * <p>从 `stores/agent.ts` 抽出。判据原样搬家：一次「全局失效」抬高全局计数并清空会话级；
 * 一次「会话失效」只抬该会话。`get()` 把两级拼成一个不透明串，`isCurrent()` 只比字符串 ——
 * 这样迟到的响应/事件只能看见「代际变了」，不可能反推内部状态。</p>
 */
export interface ApprovalEpochs {
    /** 该会话当前的代际串（全局:会话）。 */
    get(sessionId: string): string;
    /** 迟到的响应是否仍属于当前代际。 */
    isCurrent(sessionId: string, epoch: string): boolean;
    /** 全量失效（登出 / 换工作区 / 重置）。 */
    invalidateAll(): void;
    /** 只失效单个会话。 */
    invalidateSession(sessionId: string): void;
}

export function createApprovalEpochs(): ApprovalEpochs {
    let globalEpoch = 0;
    const sessionEpochs = new Map<string, number>();

    function get(sessionId: string): string {
        return `${globalEpoch}:${sessionEpochs.get(sessionId) ?? 0}`;
    }

    return {
        get,
        isCurrent: (sessionId, epoch) => get(sessionId) === epoch,
        invalidateAll: () => {
            globalEpoch += 1;
            sessionEpochs.clear();
        },
        invalidateSession: (sessionId) => {
            sessionEpochs.set(sessionId, (sessionEpochs.get(sessionId) ?? 0) + 1);
        },
    };
}
