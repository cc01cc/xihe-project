/** 从 4xx/5xx 的 problem 响应里取 `detail`；读不出来就返回 null（调用方自己兜文案）。 */
export async function readProblemDetail(response: Response): Promise<string | null> {
    try {
        const problem = (await response.clone().json()) as Record<string, unknown>;
        return typeof problem?.detail === "string" ? problem.detail : null;
    } catch {
        return null;
    }
}

/**
 * 读出 429 的 problem code，只认订阅者上限（其它 429 交回既有重连路径）。
 *
 * ⚠️ 调用方拿到上限后必须停止重连，不要「优化」回退避重试：上限是持续态（同一用户或工作区的
 * 并发订阅数），退避重试每 1s/2s/4s… 都会再撞一次同一个已满通道 —— 持续占配额，且用户侧只看到
 * 「页面不刷新」。该约束由 `__tests__/useUserChannelSSE.spec.ts` 的两条用例钉住
 * （上限 ⇒ 零重连；普通 503 ⇒ 仍退避）。
 */
export async function readSubscriberLimit(
    response: Response,
    limitCodes: readonly string[],
): Promise<{ code: string; detail: string | null } | null> {
    if (response.status !== 429) return null;
    let problem: Record<string, unknown> | null = null;
    try {
        problem = (await response.clone().json()) as Record<string, unknown>;
    } catch {
        return null;
    }
    const code = typeof problem?.code === "string" ? problem.code : null;
    if (!code || !limitCodes.includes(code)) return null;
    return { code, detail: typeof problem?.detail === "string" ? problem.detail : null };
}
