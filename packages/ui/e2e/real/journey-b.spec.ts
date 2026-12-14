// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)
// Journey-b evidence — manual workspace mutations.
// B1: human-readable error while Runtime is down, then recovery after restart;
// B2: the user-direct UI mutation lands as a direct-user MCP invocation.
// Host profile only. Run via:
//   node scripts/e2e-host.mjs --retries=0 e2e/real/journey-b.spec.ts
// The spec kills the isolated Runtime process itself; the restart is guarded
// unconditionally in B1-fail-human's finally and re-checked in B1-recover
// so a failed B1 assertion can no longer leave the runtime dead
// for the remaining serial specs. The restarted process is
// intentionally LEFT RUNNING so the remaining specs in a full @host run keep a
// working Runtime (the previous afterAll kill cascaded into every later
// Runtime-dependent spec); the isolated runner reaps it by port during
// teardown. On a dev stack, restart the runtime afterwards with `mise run
// dev:runtime`.
import { execSync, spawn } from "node:child_process";
import { existsSync, mkdirSync, openSync, closeSync, unlinkSync, writeFileSync } from "node:fs";
import path from "node:path";
import { test, expect, type APIRequestContext, type Locator, type Page } from "@playwright/test";
import { registerJourneyUser, seedPage, type JourneyContext } from "./helpers/journey";
import { EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;
const RUNTIME_PORT = Number(process.env.XIHE_RUNTIME_PORT || "12633");
const RUNTIME_DIR = path.resolve(process.cwd(), "../runtime");
const RUNTIME_EXE_NAME = process.platform === "win32" ? "xihe-runtime.exe" : "xihe-runtime";
// The restart binary must survive an external CARGO_TARGET_DIR.
// The host runner injects XIHE_RUNTIME_EXE (the binary it actually launched,
// resolved across the same candidates); the local fallback mirrors cargo's
// debug/release resolution so standalone runs keep working, and a miss reports
// every probed path instead of a single hard-coded location.
function runtimeBinaryCandidates(): string[] {
    const external = process.env.CARGO_TARGET_DIR;
    return [
        ...(external
            ? [
                  path.join(external, "debug", RUNTIME_EXE_NAME),
                  path.join(external, "release", RUNTIME_EXE_NAME),
              ]
            : []),
        path.join(RUNTIME_DIR, "target", "debug", RUNTIME_EXE_NAME),
        path.join(RUNTIME_DIR, "target", "release", RUNTIME_EXE_NAME),
    ];
}
// XIHE_WORKSPACE_HOST_ROOT is process-level fixed by e2e-host.mjs; the per-round
// XIHE_E2E_RUN_ID rotates (`-r2`, ...) so deriving the root from it forks on round 2+.
const HOST_ROOT =
    process.env.XIHE_WORKSPACE_HOST_ROOT ??
    path.resolve(
        process.cwd(),
        "../../.tmp/e2e-host",
        process.env.XIHE_E2E_RUN_ID ?? "unknown-run",
    );
// 运行证据写 .local（已 gitignore）；需要入册时再把摘要/截图拷入对应 PLAN evidence。
// 重启轮次会在旧路径重建 evidence 目录。
const EVIDENCE_DIR = path.resolve(process.cwd(), "../../.local/evidence/journey-b"),
    // The humanized copy for RUNTIME_UNAVAILABLE per the current
    // mapping (packages/ui/src/lib/errorMessages.ts); the
    // "沙盒未就绪" copy moved to MCP_STREAM_*. Hard-coded verbatim so a future
    // copy drift keeps failing this assertion instead of silently passing.
    HUMAN_RUNTIME_DOWN =
        "工作区运行时未就绪（Runtime 不可达），请确认服务已启动后重试；若持续失败请联系管理员";

let ctx: JourneyContext;

function evidencePath(name: string): string {
    mkdirSync(EVIDENCE_DIR, { recursive: true });
    return path.join(EVIDENCE_DIR, name);
}

function listeningPid(port: number): number | null {
    try {
        if (process.platform === "win32") {
            const out = execSync("netstat -ano -p tcp", { encoding: "utf8" });
            const line = out
                .split(/\r?\n/)
                .find((l) => l.includes(`:${port} `) && l.includes("LISTENING"));
            const pid = line?.trim().split(/\s+/).pop();
            return pid ? Number(pid) : null;
        }
        const out = execSync(`lsof -ti tcp:${port} -sTCP:LISTEN`, { encoding: "utf8" });
        return out.trim() ? Number(out.trim().split(/\s+/)[0]) : null;
    } catch {
        return null;
    }
}

function killPidTree(pid: number): void {
    if (process.platform === "win32") {
        execSync(`taskkill /PID ${pid} /T /F`, { stdio: "ignore" });
    } else {
        process.kill(pid, "SIGTERM");
    }
}

async function fetchOk(url: string, timeoutMs = 2000): Promise<boolean> {
    const controller = new AbortController(),
        timer = setTimeout(() => controller.abort(), timeoutMs);
    try {
        const res = await fetch(url, { signal: controller.signal });
        return res.ok;
    } catch {
        return false;
    } finally {
        clearTimeout(timer);
    }
}

async function waitForHttp(url: string, timeoutMs = 120000): Promise<void> {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
        if (await fetchOk(url)) return;
        await new Promise((resolve) => setTimeout(resolve, 1000));
    }
    throw new Error(`${url} not ready within ${timeoutMs}ms`);
}

/**
 * declare this service stop to the host runner *before* it happens.
 *
 * The runner's fail-fast only looked at "which phase did the exit happen in", so this spec's
 * intentional Runtime kill was classified as a real crash and aborted the run (masking every
 * later spec in the batch). The declaration is a file in the run directory the runner passed via
 * `XIHE_E2E_EXPECTED_EXIT_DIR`; the runner consumes it single-use and logs a warning with this
 * spec name + window instead of aborting. No directory provided (standalone spec run, mock lane)
 * ⇒ no declaration and today's behaviour is unchanged.
 *
 * @returns disposer that removes the declaration if the exit never happened.
 */
function declareExpectedServiceExit(service: string, windowMs = 120000): () => void {
    const dir = process.env.XIHE_E2E_EXPECTED_EXIT_DIR;
    if (!dir) return () => {};
    const file = path.join(dir, `${service}.json`);
    const startedAt = Date.now();
    try {
        mkdirSync(dir, { recursive: true });
        writeFileSync(
            file,
            JSON.stringify({
                service,
                spec: "journey-b.spec.ts:B1-fail-human",
                startedAt,
                expiresAt: startedAt + windowMs,
            }),
            "utf8",
        );
    } catch {
        // A missing declaration only means we fall back to the plain fail-fast path.
        return () => {};
    }
    return () => {
        try {
            unlinkSync(file);
        } catch {
            // already consumed by the runner
        }
    };
}

async function killRuntime(): Promise<void> {
    const pid = listeningPid(RUNTIME_PORT);
    expect(pid, `runtime PID on port ${RUNTIME_PORT}`).not.toBeNull();
    killPidTree(pid as number);
    // No fixed sleep: poll the readiness probe until the port stops answering.
    await expect
        .poll(async () => fetchOk(`http://127.0.0.1:${RUNTIME_PORT}/health`), {
            message: "runtime /health must stop responding after the kill",
            timeout: LONG_TIMEOUT_MS,
            intervals: [500, 1000, 2000],
        })
        .toBe(false);
}

function resolveRuntimeExe(): string | null {
    const injected = process.env.XIHE_RUNTIME_EXE;
    if (injected && existsSync(injected)) return injected;
    return runtimeBinaryCandidates().find((candidate) => existsSync(candidate)) ?? null;
}

async function spawnRuntime(): Promise<void> {
    const probed = [process.env.XIHE_RUNTIME_EXE, ...runtimeBinaryCandidates()].filter(
        (candidate): candidate is string => Boolean(candidate),
    );
    const runtimeExe = resolveRuntimeExe();
    expect(
        runtimeExe,
        `runtime binary not found; probed paths: ${[...new Set(probed)].join(", ")}`,
    ).toBeTruthy();
    const logFile = path.join(HOST_ROOT, "logs", "journey-b-runtime-restart.log");
    mkdirSync(path.dirname(logFile), { recursive: true });
    const fd = openSync(logFile, "a");
    try {
        const child = spawn(runtimeExe as string, [], {
            cwd: RUNTIME_DIR,
            detached: true,
            windowsHide: true,
            stdio: ["ignore", fd, fd],
            env: {
                ...process.env,
                XIHE_ENV: "dev",
                // The Runtime reads only its two directional credentials
                // (runtime_auth.rs:11-12, validate_startup at :91).
                XIHE_RUNTIME_INBOUND_TOKEN: process.env.XIHE_RUNTIME_INBOUND_TOKEN ?? "",
                XIHE_RUNTIME_SERVICE_TOKEN: process.env.XIHE_RUNTIME_SERVICE_TOKEN ?? "",
                XIHE_E2E_RUN_ID: process.env.XIHE_E2E_RUN_ID ?? "",
                XIHE_WORKSPACE_HOST_ROOT: HOST_ROOT,
                XIHE_LOG_DIR: path.join(HOST_ROOT, "logs"),
                XIHE_LOAD_DOTENV: "0",
                XIHE_REMOTE_MCP_ALLOW_INSECURE_LOCAL: "true",
                XIHE_RUNTIME_PORT: String(RUNTIME_PORT),
                XIHE_CP_URL: `http://127.0.0.1:${process.env.XIHE_CP_PORT || "12631"}`,
                XIHE_WORKSPACE_IMAGE: "xihe/workspace:latest",
            } as Record<string, string>,
        });
        child.unref();
    } finally {
        closeSync(fd);
    }
    await waitForHttp(`http://127.0.0.1:${RUNTIME_PORT}/health`);
    await waitForHttp(`http://127.0.0.1:${RUNTIME_PORT}/ready`);
}

/**
 * Restart the runtime only when it is actually down, so the B1
 * finally and B1-recover can both call this without double-spawning onto the
 * same port. Recovery must not depend on B1 assertions passing: in serial mode
 * a failed assertion would otherwise skip the only restart point and cascade
 * into every later Runtime-dependent spec.
 */
async function ensureRuntimeUp(request: APIRequestContext): Promise<void> {
    if (await fetchOk(`http://127.0.0.1:${RUNTIME_PORT}/health`)) return;
    await spawnRuntime();
    // CP must observe the runtime again before the UI retries the mutation.
    await expect
        .poll(
            async () => {
                const res = await request.post(`${CP_URL}/api/v1/mcp`, {
                    headers: {
                        Authorization: `Bearer ${ctx.authToken}`,
                        "Content-Type": "application/json",
                        Accept: "application/json, text/event-stream",
                        "MCP-Protocol-Version": "2026-07-28",
                        "X-Workspace-Id": ctx.workspaceId,
                    },
                    data: {
                        jsonrpc: "2.0",
                        method: "tools/call",
                        id: 90,
                        params: { name: "read_file", arguments: { path: "journey-b/seed.md" } },
                    },
                });
                return res.status();
            },
            {
                message: "CP→Runtime read_file must recover after restart",
                timeout: LONG_TIMEOUT_MS,
                intervals: [2000],
            },
        )
        .toBe(200);
}

/** Directory nodes render the expand arrow inside the button, so match by suffix. */
function dirButton(page: Page): Locator {
    return page.getByRole("button", { name: /journey-b$/ });
}

/** Wait for the file node; only click the directory when it stayed collapsed. */
async function ensureFileVisible(page: Page, fileName: string): Promise<Locator> {
    const file = page.getByRole("button", { name: fileName, exact: true });
    try {
        await expect(file).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    } catch {
        // The refresh may have kept the directory expanded already (the store
        // keeps the parent path); only toggle when the node truly never appeared.
        await dirButton(page).click();
        await expect(file).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    }
    return file;
}

/** Right-click a directory node, open New File, submit a name and return the modal. */
async function createFileThroughUi(
    page: Page,
    dirName: string,
    fileName: string,
): Promise<Locator> {
    await page.getByRole("button", { name: new RegExp(`${dirName}$`) }).click({ button: "right" });
    await page.getByRole("menuitem", { name: /^New File$/ }).click();
    const modal = page.getByTestId("modal-content");
    await expect(modal).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await modal.getByRole("textbox").fill(fileName);
    await modal.getByTestId("file-node-create-submit").click();
    return modal;
}

test.describe("@host Journey B — manual workspace mutations (PLAN-0353 D1)", () => {
    test.describe.configure({ mode: "serial" });

    test.beforeAll(async ({ request }) => {
        ctx = await registerJourneyUser(request, "JourneyB");
        // Seed a directory so the file tree offers the directory-level New File menu.
        const seed = await request.post(`${CP_URL}/api/v1/mcp`, {
            headers: {
                Authorization: `Bearer ${ctx.authToken}`,
                "Content-Type": "application/json",
                Accept: "application/json, text/event-stream",
                "MCP-Protocol-Version": "2026-07-28",
                "X-Workspace-Id": ctx.workspaceId,
            },
            data: {
                jsonrpc: "2.0",
                method: "tools/call",
                id: 1,
                params: {
                    name: "write_file",
                    arguments: { path: "journey-b/seed.md", content: "# Journey B seed" },
                },
            },
        });
        expect(seed.status(), `seed write failed: ${seed.status()} ${await seed.text()}`).toBe(200);
    });

    test("B2-audit-user: UI manual mutation lands as a direct-user MCP invocation", async ({
        page,
        request,
    }) => {
        seedPage(page, ctx);
        await page.goto("/workbench/" + ctx.workspaceId, { waitUntil: "load" });
        await expect(dirButton(page)).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        const fileName = `journey-b-b2-${Date.now()}.md`;
        const modal = await createFileThroughUi(page, "journey-b", fileName);
        await expect(modal).toBeHidden({ timeout: LONG_TIMEOUT_MS });
        await expect(await ensureFileVisible(page, fileName)).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });

        // Audit view proves direct-user MCP provenance and visible history.
        let auditEntryId = "";
        await expect
            .poll(
                async () => {
                    const res = await request.get(
                        `${CP_URL}/api/v1/audit/entries?type=mcp_invocation&size=10`,
                        { headers: ctx.headers },
                    );
                    if (!res.ok()) return "http";
                    const body = (await res.json()) as {
                        entries?: Array<{
                            id: string;
                            summary?: string;
                            source?: string;
                            workspaceId?: string;
                        }>;
                    };
                    const entry = (body.entries ?? []).find(
                        (candidate) =>
                            candidate.summary === "write_file" &&
                            candidate.source === "direct_user" &&
                            candidate.workspaceId === ctx.workspaceId,
                    );
                    if (entry) {
                        auditEntryId = entry.id;
                        return "ok";
                    }
                    return "pending";
                },
                {
                    message: "a write_file mcp_invocation audit entry must exist",
                    timeout: LONG_TIMEOUT_MS,
                    intervals: [1000, 2000],
                },
            )
            .toBe("ok");

        await page.goto("/settings/audit", { waitUntil: "load" });
        await expect(page.getByTestId("settings-audit-heading")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        const entryRow = page.getByTestId(`settings-audit-entry-${auditEntryId}`);
        await expect(entryRow).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await entryRow.click();
        await expect(page.getByTestId("settings-audit-items")).toContainText("write_file", {
            timeout: LONG_TIMEOUT_MS,
        });
        await page.screenshot({
            scale: "css",
            path: evidencePath("b2-audit.png"),
            fullPage: false,
        });
    });

    test("B1-fail-human: Runtime down yields the human-readable runtime-unreachable error", async ({
        page,
        request,
    }) => {
        // Load the tree while Runtime is still up: with Runtime down a cold tree
        // load replaces the panel with its own error state and there is no node to
        // right-click. The B1 assertion targets the mutation path's error copy.
        seedPage(page, ctx);
        await page.goto("/workbench/" + ctx.workspaceId, { waitUntil: "load" });
        await expect(dirButton(page)).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        // the next exit of the Runtime is intentional — tell the runner before killing it.
        const clearExpectedExit = declareExpectedServiceExit("runtime");
        try {
            await killRuntime();

            const fileName = `journey-b-b1-error-${Date.now()}.md`;
            // An unreachable Runtime is unified into
            // 503 RUNTIME_UNAVAILABLE (McpProxyController.dependencyFailure);
            // a 502 expectation would time out here.
            const problemResponse = page.waitForResponse(
                (res) =>
                    res.url().includes("/api/v1/mcp") &&
                    res.status() === 503 &&
                    (res.request().postData() ?? "").includes("write_file"),
            );
            await createFileThroughUi(page, "journey-b", fileName);
            const problem = (await (await problemResponse).json()) as { code?: string };
            expect(problem.code, `problem body: ${JSON.stringify(problem)}`).toBe(
                "RUNTIME_UNAVAILABLE",
            );
            // **建文件失败是文件级故障**，不再把整棵树报成
            // 「文件树加载失败」。文案仍逐字钉住 RUNTIME_UNAVAILABLE 的可读化结果；
            // 出口从「重试整棵树」换成文件级提示的关闭/重试动作（树本身没坏，不该提议重载它）。
            await expect(page.getByText(HUMAN_RUNTIME_DOWN).first()).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
            await expect(page.getByTestId("workspace-file-op-error")).toBeVisible();
            await expect(page.getByTestId("workspace-tree-error")).toHaveCount(0);
            await expect(
                page.getByRole("button", { name: fileName, exact: true }),
            ).not.toBeVisible();
            await page.screenshot({
                scale: "css",
                path: evidencePath("b1-error.png"),
                fullPage: false,
            });
        } finally {
            clearExpectedExit();
            // Recovery is unconditional — a failed assertion above
            // must not leave the runtime dead for the remaining serial specs.
            await ensureRuntimeUp(request);
        }
    });

    test("B1-recover: Runtime restart restores manual create/delete with visible tree changes", async ({
        page,
        request,
    }) => {
        // No-op when B1-fail-human's finally already restored the runtime; still
        // restarts it when this test is reached with the runtime down.
        await ensureRuntimeUp(request);

        seedPage(page, ctx);
        await page.goto("/workbench/" + ctx.workspaceId, { waitUntil: "load" });
        await expect(dirButton(page)).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        const fileName = `journey-b-b1-recover-${Date.now()}.md`;
        const modal = await createFileThroughUi(page, "journey-b", fileName);
        await expect(modal).toBeHidden({ timeout: LONG_TIMEOUT_MS });
        const created = await ensureFileVisible(page, fileName);
        await expect(created).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        // Delete again through the context menu: the tree must reflect both mutations.
        await created.click({ button: "right" });
        await page.getByRole("menuitem", { name: /^Delete/ }).click();
        const deleteModal = page.getByTestId("modal-content");
        await expect(deleteModal).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await deleteModal.getByTestId("file-node-delete-submit").click();
        await expect(created).not.toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await page.screenshot({
            scale: "css",
            path: evidencePath("b1-recover.png"),
            fullPage: false,
        });
    });
});
