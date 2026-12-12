import { defineConfig, type ReporterDescription } from "@playwright/test";
import { SERVER_START_TIMEOUT_MS, TEST_TIMEOUT_MS } from "./timeouts";
import { mockApiEnvFor, resolveExpectedChain } from "./helpers/chain";

// The default port must not land in the shared stack range (source: scripts/lib/stack-ports.mjs).
// A default that overlapped stack-1 made unset XIHE_UI_PORT runs bind to another instance and
// report readings for a different object. Use the non-stack port 12750 and say when it is in use.
const UI_PORT = process.env.XIHE_UI_PORT || "12750",
    externalServer = process.env.XIHE_E2E_EXTERNAL_SERVER === "1";
const e2eProfile = process.env.XIHE_E2E_PROFILE || "all",
    headed = process.env.XIHE_E2E_HEADED === "1";

// Without XIHE_UI_PORT, say that the default port is in use so a stray UI is not mistaken for a stack.
if (!process.env.XIHE_UI_PORT) {
    console.log(
        `[e2e] XIHE_UI_PORT 未设置 ⇒ 使用默认端口 ${UI_PORT}（非 stack 段）`,
    );
}

/**
 * Chain declaration + self-proof.
 *
 * The mock lane's `webServer.command` is `pnpm dev`; whether `/settings|/workspace/**` HTML
 * comes from the vite mock middleware depends on `XIHE_UI_MOCK_API=1`. Reading that flag from
 * the caller's shell meant the same command could run against `index.html` or
 * `preview-real.html` with no visible difference in the report.
 *
 * Now `resolveExpectedChain()` decides the expected chain (explicit `XIHE_E2E_EXPECT_CHAIN`
 * first, else derived from `XIHE_UI_MOCK_API`) and `webServer.env` writes the matching value
 * explicitly. `globalSetup` then proves the actual chain with a real request and fails the run
 * on mismatch.
 */
const expectedChain = resolveExpectedChain();
const baseEnv = Object.fromEntries(
    Object.entries(process.env).filter(([, value]) => value !== undefined),
) as Record<string, string>;

// Bounded actionTimeout: without it a locator action on zero matching elements waits forever,
// so a stuck `boundingBox()` can only be killed by the test timeout and `.catch(() => null)`
// never fires. 5000ms is above the page settle/frame window and far below the test timeout, so
// the same failure becomes fast instead of a hang.
const ACTION_TIMEOUT_MS = 5000;
const browserChannel = process.env.XIHE_E2E_BROWSER_CHANNEL;
const viewport = (() => {
    const match = /^(\d+)x(\d+)$/.exec(process.env.XIHE_E2E_VIEWPORT ?? "");
    if (match) return { width: Number(match[1]), height: Number(match[2]) };
    return { width: 1920, height: 1080 };
})();
// Traces can capture APIRequestContext request bodies; turn them off whenever real provider
// credentials are present in the test process.

// Full and subset runs must write different report files. A subset run (explicit spec files)
// previously overwrote the full report, so `check:mock-baseline` read subset numbers: the gate
// computed correctly, but on the wrong input.
// Detect a subset from argv instead of requiring an env var: explicit `*.spec.ts` means subset.
const EXPLICIT_SPEC_FILES = process.argv
    .slice(2)
    .some((arg) => /(^|[\\/])[^\\/]+\.spec\.ts$/.test(arg));
const REPORT_FILE =
    process.env.XIHE_MOCK_REPORT_FILE ??
    (EXPLICIT_SPEC_FILES ? ".mock-report.subset.json" : ".mock-report.json");
// Per-lane artifact directory: concurrent lanes sharing `test-results/` clear each other's files.
//
// Two Playwright processes sharing `packages/ui/test-results/`
// 时，后启动的那个开跑即清空目录 ⇒ 先启动的那个在 `browserContext.close` 写 trace 时拿到
// `ENOENT … playwright-artifacts-N\traces\…`；**那条失败的 error 里没有任何断言失败**，
// 于是它伪装成「测试失败」（2026-11-15 实测：一次跑出 2 failed，改 `--output` 独立目录后 6 passed）。
//
// Default: no `outputDir` key (Playwright keeps `packages/ui/test-results`, existing gate and
// report paths unchanged). The override applies only when set. Never hide flakiness with
// `retries`: fix it or print the occurrence count, never silently.
const MOCK_OUTPUT_DIR = process.env.XIHE_MOCK_OUTPUT_DIR;
if (MOCK_OUTPUT_DIR) {
    console.log(`[e2e] XIHE_MOCK_OUTPUT_DIR=${MOCK_OUTPUT_DIR} ⇒ artifact 目录已按 lane 隔离`);
}

const REPORTERS: ReporterDescription[] | undefined =
    process.env.XIHE_MOCK_REPORT === "1"
        ? [["list"], ["json", { outputFile: REPORT_FILE }]]
        : undefined;

// Print both the report destination and any reporter override: `--reporter=line` on the command
// line replaces the config reporter, so the JSON reporter never runs while the caller sees
// "finished" and assumes the report was updated. Do not add a wrapper script: another entry
// point, argument filtering and exit-code handling are worse than one diagnostic line.
const ARGV_REPORTER = process.argv.slice(2).filter((arg) => arg.startsWith("--reporter"));
// Print only in the main process: a worker's `process.argv` has no spec arguments, so
// `EXPLICIT_SPEC_FILES` is false there and would log the wrong report name.
if (process.env.XIHE_MOCK_REPORT === "1" && process.env.TEST_WORKER_INDEX === undefined) {
    if (ARGV_REPORTER.length > 0) {
        console.log(
            `[e2e] 命令行 ${ARGV_REPORTER.join(" ")} 覆盖 config reporter ⇒ 本跑不产出 JSON 报告（${REPORT_FILE} 不会更新）；要报告就别传 --reporter`,
        );
    } else {
        console.log(
            `[e2e] 报告落点 ${REPORT_FILE}（要按 lane 隔离就同时设 XIHE_MOCK_REPORT_FILE）`,
        );
    }
}

export default defineConfig({
    testDir: "..",
    testMatch: ["e2e/mock/*.spec.ts", "e2e/real/*.spec.ts", "e2e/headed/*.spec.ts"],
    ...(REPORTERS ? { reporter: REPORTERS } : {}),
    ...(MOCK_OUTPUT_DIR ? { outputDir: MOCK_OUTPUT_DIR } : {}),
    timeout: TEST_TIMEOUT_MS,
    retries: 1,
    use: {
        baseURL: `http://localhost:${UI_PORT}`,
        actionTimeout: ACTION_TIMEOUT_MS,
        headless: !headed,
        ...(browserChannel ? { channel: browserChannel } : {}),
        viewport,
        deviceScaleFactor: 2,
        screenshot: "only-on-failure",
        trace:
            process.env.XIHE_E2E_REAL_KEY ||
            process.env.XIHE_E2E_REAL_XIAOMI_KEY ||
            process.env.XIHE_E2E_REAL_DASHSCOPE_KEY
                ? "off"
                : "retain-on-failure",
    },
    expect: {
        toHaveScreenshot: {
            animations: "disabled",
            threshold: 0.2,
            maxDiffPixelRatio: 0.01,
        },
    },
    grep: e2eProfile === "host" ? /@host/ : undefined,
    grepInvert: e2eProfile === "compose" ? /@host/ : undefined,
    // 链路自证：mock 车道必跑；显式声明了链路（可用于 external server 的反向验证）也跑。
    globalSetup:
        !externalServer && e2eProfile === "mock"
            ? "./chain-proof.setup.ts"
            : process.env.XIHE_E2E_EXPECT_CHAIN
              ? "./chain-proof.setup.ts"
              : undefined,
    webServer: externalServer
        ? undefined
        : {
              command: "pnpm dev",
              port: Number(UI_PORT),
              timeout: SERVER_START_TIMEOUT_MS,
              // 2026-10-31 用户批准：多车道并行时禁止复用既有 dev server。
              // 复用会让测试跑在「别人 worktree 的代码」上却报本车道的结果（假绿）；
              // 端口被占时应显式失败并换一个已登记 stack 端口，而不是静默复用。
              reuseExistingServer: false,
              // Inject XIHE_UI_PORT explicitly (not inherited from the shell) so the served HTML and
              // the declared chain share one source. Without it, vite falls back to its own default
              // and the wait port times out.
              env: {
                  ...baseEnv,
                  XIHE_UI_PORT: UI_PORT,
                  XIHE_UI_MOCK_API: mockApiEnvFor(expectedChain.chain),
              },
          },
});
