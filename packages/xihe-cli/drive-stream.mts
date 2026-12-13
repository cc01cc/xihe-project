/**
 * Drive transport: the thin CP client, the session SSE subscription (it counts frames,
 * not just "connected"), run polling to a terminal state, and the timing constants
 * those two impose. Split out of drive.mts to stay under the 500-line product budget;
 * drive.mts re-exports the polling helper unchanged.
 */
const POLL_INTERVAL_MS = 500;
const SSE_CONNECT_TIMEOUT_MS = 10_000;
const SSE_BUFFER_LIMIT = 256 * 1024;
/** 终态之后再看多久事件（事件可能比 run 状态晚到一帧）。0 事件时用满，有事件立刻退出。 */
export const SETTLE_MS = 1_000;
/** 事件名样本上限：receipt 要能读，不能把整条流倒进去。 */
const MAX_EVENT_SAMPLES = 40;

// ChatRunRepository：active = accepted/queued/running/streaming/awaiting_approval/dispatching，
// terminal = 下面这五个（与 xihe-cli/verify.mjs:22 同一口径；那边未导出，故此处重复常量 ——
// 权威定义在 CP 侧，两处都只是读它）。
const TERMINAL_STATUSES = new Set(['succeeded', 'failed', 'partial', 'ambiguous', 'cancelled']);
export const TERMINAL_SUCCESS = 'succeeded';

/**
 * 开一条会话 SSE 并持续计数。
 *
 * <p>必须**持续读**（而不是只读到 `connected` 就撒手）：不读则背压让后续帧堆在 TCP 里，
 * 「事件数」会系统性偏小 —— 而事件数正是本命令的假绿判据。</p>
 *
 * @returns {Promise<{connected: boolean, reason: string|null,
 *                    stop: () => Promise<number>, snapshot: () => {frames: number, names: string[]}}>}
 */
export async function openEventStream({
    apiBase, fetchImpl, token, workspaceId, sessionId, sleep,
    connectTimeoutMs = SSE_CONNECT_TIMEOUT_MS, now = Date.now,
}: any) {
    const controller = new AbortController();
    const headers = { Authorization: `Bearer ${token}`, Accept: 'text/event-stream' };
    if (workspaceId) headers['X-Workspace-Id'] = workspaceId;
    let response;
    try {
        response = await fetchImpl(
            `${apiBase}/api/v1/events?sessionId=${encodeURIComponent(sessionId)}`,
            { headers, signal: controller.signal },
        );
    } catch (error) {
        const aborted = error?.name === 'AbortError' || error?.name === 'TimeoutError';
        return {
            connected: false,
            reason: aborted ? 'SSE_CONNECT_TIMEOUT' : 'SSE_CONNECT_FAILED',
            stop: async () => 0,
            snapshot: () => ({ frames: 0, names: [] }),
        };
    }
    if (!response.ok || !response.body) {
        try { controller.abort(); } catch { /* 已关 */ }
        return {
            connected: false,
            reason: `SSE_HTTP_${response.status}`,
            stop: async () => 0,
            snapshot: () => ({ frames: 0, names: [] }),
        };
    }

    const state = { frames: 0, names: [], connected: false };
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let eventName = null;
    let dataLines = [];
    const dispatch = () => {
        if (dataLines.length === 0 && eventName === null) return;
        const name = eventName ?? 'message';
        if (name === 'connected') {
            // CP 连上时先发一条合成事件（ChatController.java:506）：它证明「流开了」，
            // 不证明「run 干了活」，故不计入事件数。
            state.connected = true;
        } else {
            state.frames += 1;
            if (state.names.length < MAX_EVENT_SAMPLES) state.names.push(name);
        }
        eventName = null;
        dataLines = [];
    };
    const feed = (line) => {
        if (line.startsWith(':')) return; // heartbeat 注释行
        if (line === '') { dispatch(); return; }
        const colon = line.indexOf(':');
        const field = colon === -1 ? line : line.slice(0, colon);
        let value = colon === -1 ? '' : line.slice(colon + 1);
        if (value.startsWith(' ')) value = value.slice(1);
        if (field === 'event') eventName = value;
        else if (field === 'data') dataLines.push(value);
    };

    const pump = (async () => {
        try {
            for (;;) {
                const { done, value } = await reader.read();
                if (done) break;
                buffer += decoder.decode(value, { stream: true });
                const lines = buffer.split('\n');
                buffer = lines.pop() ?? '';
                for (const raw of lines) feed(raw.endsWith('\r') ? raw.slice(0, -1) : raw);
                if (buffer.length > SSE_BUFFER_LIMIT) buffer = '';
            }
            if (buffer !== '') feed(buffer);
            dispatch();
        } catch { /* abort/关闭：设计内退出 */ }
    })();
    pump.catch(() => {});

    // 等 connected（或超时）：判据是「读到 connected 事件」，不是固定 sleep。
    const deadline = now() + connectTimeoutMs;
    while (!state.connected && now() < deadline) {
        await sleep(50);
    }
    return {
        connected: state.connected,
        reason: state.connected ? null : 'SSE_NOT_CONNECTED',
        stop: async () => {
            try { controller.abort(); } catch { /* 已关 */ }
            try { await Promise.race([pump, sleep(1_000)]); } catch { /* 忽略 */ }
            return state.frames;
        },
        snapshot: () => ({ frames: state.frames, names: [...state.names] }),
    };
}

/**
 * 轮询 run 到终态。
 *
 * @returns {Promise<{outcome: string, status: string|null, terminalOutcome: string|null,
 *                    errorCode: string|null, waitedMs: number, polls: number}>}
 *          outcome ∈ TERMINAL | AWAITING_APPROVAL | TIMEOUT | HTTP_ERROR
 */
export async function pollRunToTerminal({ client, runId, waitMs, sleep, pollIntervalMs = POLL_INTERVAL_MS, now = Date.now }: any): Promise<any> {
    const started = now();
    let polls = 0;
    for (;;) {
        polls += 1;
        const response = await client.call('GET', `/api/v1/chat/runs/${encodeURIComponent(runId)}`);
        const body = response.body ?? {};
        const status = typeof body.status === 'string' ? body.status : null;
        const snapshot = {
            status,
            terminalOutcome: typeof body.terminalOutcome === 'string' ? body.terminalOutcome : null,
            errorCode: typeof body.errorCode === 'string' ? body.errorCode : null,
            waitedMs: now() - started,
            polls,
        };
        if (status !== null && TERMINAL_STATUSES.has(status)) return { outcome: 'TERMINAL', ...snapshot };
        if (status === 'awaiting_approval') return { outcome: 'AWAITING_APPROVAL', ...snapshot };
        if (response.status === 0 || response.status >= 500 || response.status === 404) {
            return { outcome: 'HTTP_ERROR', ...snapshot, httpStatus: response.status, code: response.code };
        }
        if (now() - started >= waitMs) return { outcome: 'TIMEOUT', ...snapshot };
        await sleep(pollIntervalMs);
    }
}
