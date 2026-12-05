// task-252: the single timeout budget for Playwright E2E.
//
// User ruling 2026-11-08: E2E waits are budgeted so a slow/broken step fails in seconds instead
// of minutes. Defaults: action/assertion 10 s, whole-test 30 s, and a `LONG_TIMEOUT_MS` escape
// hatch (30 s) that may only be used with a `// timeout-exempt: <reason>` marker (hard cap 60 s,
// enforced by scripts/check-e2e-timeouts.mjs).
//
// Every value is env-overridable (E2E_*_TIMEOUT_MS) for slow machines/CI lanes; the override is
// read at process start, so `E2E_ACTION_TIMEOUT_MS=5000 pnpm exec playwright test` tightens a run
// without editing code.
const envMs = (name: string, fallbackMs: number): number => {
    const raw = process.env[name];
    if (!raw) return fallbackMs;
    const parsed = Number(raw);
    return Number.isFinite(parsed) && parsed > 0 ? parsed : fallbackMs;
};

/** Budget for actions (click, fill, waitForEvent, ...): default 10 s. */
export const ACTION_TIMEOUT_MS = envMs("E2E_ACTION_TIMEOUT_MS", 10_000);

/** Budget for assertions (`expect(...).toBeVisible`, `expect.poll`): default 10 s. */
export const EXPECT_TIMEOUT_MS = envMs("E2E_EXPECT_TIMEOUT_MS", 10_000);

/** Whole-test budget (`test.setTimeout` / Playwright `timeout`): default 30 s. */
export const TEST_TIMEOUT_MS = envMs("E2E_TEST_TIMEOUT_MS", 30_000);

/**
 * Reviewed escape hatch for a genuinely long E2E step (real provider turn, multi-phase boot):
 * default 30 s, hard cap 60 s in the budget gate. Only legal together with
 * `// timeout-exempt: <reason>`.
 */
export const LONG_TIMEOUT_MS = envMs("E2E_LONG_TIMEOUT_MS", 30_000);

/** Upper bound the budget gate accepts for an exempted literal. */
export const LONG_TIMEOUT_CAP_MS = 60_000;

/** Playwright `webServer` start budget (the UI dev server, not a test wait): default 120 s. */
export const SERVER_START_TIMEOUT_MS = envMs("E2E_SERVER_START_TIMEOUT_MS", 120_000);

/**
 * Real-provider 轮询预算（`e2e/real/**` 里 `while (Date.now() < deadline)` 的等待上限）。
 *
 * <p>为什么单列：这些等待等的不是 UI 渲染，而是真 provider 的一轮往返（30–180 s），
 * 塞进 `TEST_TIMEOUT_MS`/`LONG_TIMEOUT_MS` 会让「整测超时」与「这一轮没回来」两件事混成一个数；
 * 按用途分四档，值就是既有实测口径（task-237 扩门时逐个定性后保留，没有放大）。
 * 每个键可单独用 `E2E_REAL_PROVIDER_*_MS` 覆盖。</p>
 */
export const REAL_PROVIDER_POLL_MS = {
    /** 模型目录/连接目录就绪（PLAN-0503）。 */
    catalog: envMs("E2E_REAL_PROVIDER_CATALOG_MS", 30_000),
    /** 会话投影快照落地（PLAN-0680 两向）。 */
    snapshot: envMs("E2E_REAL_PROVIDER_SNAPSHOT_MS", 60_000),
    /** 页内 SSE 窗口（PLAN-0590 普通聊天）。 */
    sseWindow: envMs("E2E_REAL_PROVIDER_SSE_MS", 120_000),
    /** 终态 run 计数（x-demo 投递卡）。 */
    terminalRun: envMs("E2E_REAL_PROVIDER_TERMINAL_RUN_MS", 180_000),
    /**
     * 受管 Node 下载/校验/安装是同步 POST。36 MB 归档在慢网或代理下可能超过
     * provider 终态窗口；这只放宽“安装请求完成”的等待，不放宽 status=200 判据。
     */
    runtimeInstall: envMs("E2E_REAL_PROVIDER_RUNTIME_INSTALL_MS", 540_000),
};
