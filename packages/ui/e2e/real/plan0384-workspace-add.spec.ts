// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import { existsSync, mkdirSync, readdirSync } from "node:fs";
import path from "node:path";
import { generateE2EPassword } from "./helpers/password";
import { chooseRekaOption, expectRekaValue } from "./helpers/reka-select";
import { actionableErrors, collectPageErrors } from "./helpers/console";
import { test, expect } from "@playwright/test";
import type { Page } from "@playwright/test";
import { dockerFrozenIncluded, dockerFrozenReason } from "./helpers/docker-frozen";
import { LONG_TIMEOUT_MS } from "../timeouts";

const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;
const EVIDENCE_DIR = path.resolve(process.cwd(), "../../.local/evidence/plan0384-add-workspace");

/**
 * Windows 路径比较必须先归一化（正斜杠 + 去尾分隔符 + 小写，workspace AGENTS §路径与前端）。
 * 只用于**相等**判定，不做前缀/包含放宽。
 */
function samePath(a: string, b: string): boolean {
    const norm = (value: string) =>
        value
            .trim()
            .replace(/[\\/]+/g, "/")
            .replace(/\/+$/, "")
            .toLowerCase();
    return norm(a) === norm(b);
}

// PLAN-0384 M3 / V1–V4, V9–V12：真实浏览器完成「添加 Workspace」全流程。
// 链路：工具栏入口 → source browser 选目录 → 真实 capability preflight → 执行模式卡片
// → 确认摘要 → POST /api/v1/workspaces → Environment ready → 模式切换。
// 跑法：node scripts/e2e-host-detached.mjs e2e/real/plan0384-workspace-add.spec.ts --llm-mode=mock
test.describe("@host PLAN-0384 workspace add flow", () => {
    test.describe.configure({ mode: "serial" });

    let sharedAuth: string,
        seedWs = "",
        hostRoot = "",
        addDir = "",
        pageErrors: string[] = [];

    test.beforeEach(async ({ page }) => {
        pageErrors = collectPageErrors(page);
    });

    test.afterEach(async () => {
        // V9: the flow must not emit actionable console/page errors.
        expect(actionableErrors(pageErrors), pageErrors.join("\n")).toEqual([]);
    });

    test.beforeAll(async ({ request }) => {
        const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
        const reg = await request.post(`${CP_URL}/api/v1/auth/register`, {
            data: { email: `plan0384-add-${Date.now()}@test.com`, password, name: "Plan0384Add" },
        });
        expect([200, 201], `register failed: ${reg.status()} ${await reg.text()}`).toContain(
            reg.status(),
        );
        const regBody = await reg.json();
        sharedAuth = regBody.accessToken as string;
        const refreshToken = regBody.refreshToken as string,
            defaultWsId = String(regBody.workspaceId ?? "");
        mkdirSync(EVIDENCE_DIR, { recursive: true });

        const runId = process.env.XIHE_E2E_RUN_ID;
        if (!runId) throw new Error("PLAN-0384 host E2E requires the isolated e2e-host runner");
        // BL-547（task-175）：runner 进程内重试会把 host root 改名为 <runId>-rN；原路径
        // 在重试轮直接不存在。回退扫描同基名的轮次目录（基目录必有）。
        const hostBase = path.resolve(process.cwd(), "../../.tmp/e2e-host");
        const runBase = runId.replace(/-r\d+$/, "");
        hostRoot =
            [runId, runBase, ...readdirSync(hostBase).filter((d) => d.startsWith(runBase))]
                .map((d) => path.resolve(hostBase, d))
                .find((dir) => existsSync(dir)) ?? "";
        if (!hostRoot)
            throw new Error(`isolated host root does not exist under ${hostBase} for ${runId}`);
        addDir = path.join(hostRoot, `xihe-e2e-0384-${Date.now()}`);
        mkdirSync(addDir, { recursive: true });

        // Seed an existing workspace so the toolbar entry (not the empty state) is exercised.
        const seedDir = path.join(hostRoot, `xihe-e2e-0384-seed-${Date.now()}`);
        mkdirSync(seedDir, { recursive: true });
        const created = await request.post(`${CP_URL}/api/v1/workspaces`, {
            headers: {
                Authorization: `Bearer ${sharedAuth}`,
                "Content-Type": "application/json",
                "Idempotency-Key": `plan0384-seed-${Date.now()}`,
            },
            data: {
                name: "Plan0384 Seed",
                storageMode: "direct_attach",
                hostPath: seedDir,
                executionMode: "windows-host",
            },
        });
        expect(
            created.ok(),
            `seed workspace failed: ${created.status()} ${await created.text()}`,
        ).toBeTruthy();
        seedWs = String((await created.json()).id ?? "");
        expect(seedWs).toBeTruthy();

        // Rebind the access token so its workspace context matches the seed workspace: the
        // browser page and MCP calls otherwise 403 on the auto-created default workspace.
        await request.delete(`${CP_URL}/api/v1/workspaces/${defaultWsId}`, {
            headers: { Authorization: `Bearer ${sharedAuth}` },
        });
        const refreshed = await request.post(`${CP_URL}/api/v1/auth/refresh`, {
            data: { refreshToken },
        });
        expect(
            refreshed.ok(),
            `refresh failed: ${refreshed.status()} ${await refreshed.text()}`,
        ).toBeTruthy();
        const refreshedBody = await refreshed.json();
        expect(String(refreshedBody.workspaceId)).toBe(seedWs);
        sharedAuth = refreshedBody.accessToken as string;
    });

    function seedPage(page: Page) {
        page.addInitScript((t) => localStorage.setItem("xihe-token", t), sharedAuth);
        page.addInitScript(
            (raw) => localStorage.setItem("xihe-user", raw),
            JSON.stringify({
                id: "e2e-user",
                email: "plan0384@test.com",
                name: "Plan0384",
                workspaceId: seedWs,
            }),
        );
        page.addInitScript((ws) => localStorage.setItem("xihe-workspace", JSON.stringify(ws)), {
            id: seedWs,
            name: "Plan0384 Seed",
        });
        page.addInitScript((id) => localStorage.setItem("xihe-workspace-id", id), seedWs);
    }

    test("preflight reports detected availability for both Windows backends", async ({
        request,
    }) => {
        for (const executionMode of ["windows-mxc", "windows-host"]) {
            const res = await request.post(`${CP_URL}/api/v1/workspaces/capabilities/preflight`, {
                headers: {
                    Authorization: `Bearer ${sharedAuth}`,
                    "Content-Type": "application/json",
                },
                data: { storageMode: "direct_attach", hostPath: addDir, executionMode },
            });
            expect(
                res.ok(),
                `preflight ${executionMode} failed: ${res.status()} ${await res.text()}`,
            ).toBeTruthy();
            const body = await res.json();
            expect(body.contractVersion).toBe("v1");
            expect(body.executionMode).toBe(executionMode);
            expect(typeof body.available, JSON.stringify(body)).toBe("boolean");
            if (body.available) {
                expect(body.reason ?? "").toBe("");
            } else {
                expect(String(body.reason ?? "")).toMatch(/^[A-Z0-9_]+: .+/);
                test.info().annotations.push({
                    type: "host-capability",
                    description: `${executionMode} unavailable: ${String(body.reason)}`,
                });
            }
            if (executionMode === "windows-mxc") expect(body.maturity).toBe("experimental");
        }
    });

    test("adds a direct-attach workspace through an explicit available execution mode", async ({
        page,
        request: apiRequest,
    }) => {
        seedPage(page);
        await page.goto(`/workspace/${seedWs}`);

        // task-1023：区头 `+` 一步直达创建弹窗（不再经过菜单）。
        await page.getByTestId("sidebar-new-workspace").click();
        await expect(page.locator('[data-testid="workspace-create-dialog"]')).toBeVisible();

        // task-957（545947475）：向导单页化 + 多根。`workspace-storage-direct` /
        // `workspace-source-path` / `workspace-source-read` 已退役；`direct_attach` 是唯一
        // 存储态（`workspace-storage-single-option` 只是说明行），根目录写进
        // `workspace-root-path`，Enter 触发 commitRootPath ⇒ browse + preflight（V1 的
        // 「走 Runtime 可见源码浏览器、不用 File.path」判据不变）。
        await page.locator('[data-testid="workspace-root-path"]').fill(addDir);
        await page.locator('[data-testid="workspace-root-path"]').press("Enter");
        await expect(page.locator('[data-testid="workspace-source-browser"]')).toBeVisible();
        // task-1165：点「使用此目录」**之前**必须先等浏览面板的当前路径真的落到 addDir。
        // 为什么必须等：`WorkspaceCreateDialog.vue:773-775` 的面包段显示的就是 `sourcePath`，
        // 而开屏 `discoverSystemRoots()`（`:382-400`）会立刻 `browse(首个系统根)`（本机 = `C:\`），
        // 且 `browse()` 自带 `if (!target || sourceLoading.value) return;`（`:359-361`）——
        // 首屏那次列目录还在飞时，我们 Enter 触发的 `commitRootPath ⇒ browse(addDir)`（`:413-425`）
        // 会被**整次丢弃**，`sourcePath` 就停在 `C:\`。此时点 `workspace-source-use`
        // （`useThisDirectory` 把 `sourcePath` 写回根行，`:431-436`）会把 `C:\` 冒充成用户选
        // 的目录 ⇒ 后面 `roots[0].path === addDir` 的红属**竞态假红**，并掩盖真实行为。
        // 判据 = 面板当前路径。面包段（`:773`）是 workspace-browser 里 DOM 顺序最靠前的 `p`，
        // 底部 `sourceBrowserHint`（`:864`）在其之后 ⇒ `.first()` 命中面包段而不是提示段。
        // 等不到 addDir 即判产品缺陷，不改断言迁就。
        const browsedPath = page.getByTestId("workspace-browser").locator("p").first();
        await expect
            .poll(async () => samePath((await browsedPath.textContent()) ?? "", addDir), {
                timeout: LONG_TIMEOUT_MS,
                intervals: [200, 500, 1000],
                message:
                    `浏览面板当前路径始终不是所选目录 ${addDir}` +
                    "（首屏系统根发现与用户输入竞态：sourceLoading 期间的 browse 被整次丢弃 ⇒ 产品缺陷，非测试问题）",
            })
            .toBe(true);
        // BL-547（task-175）：点击「使用此目录」必须等按钮 enabled —— 目录读取完成前
        // `:disabled="sourceLoading || !sourcePath.trim()"` 会吞掉 click（hostPath 缺失 ⇒
        // 后续 POST payload.hostPath undefined，实测 Received: undefined）。
        const sourceUse = page.locator('[data-testid="workspace-source-use"]');
        await expect(sourceUse).toBeEnabled({ timeout: LONG_TIMEOUT_MS });
        await sourceUse.click();
        // task-1165：写回后根输入框必须仍是 addDir —— 变成 `C:\` 就是默认根覆盖了用户输入。
        // 用 samePath 而不是 `toHaveValue` 正则：分隔符形态由 Runtime 回包归一，
        // 断言的是「同一个目录」而不是「同一串字符」。
        const rootPathInput = page.locator('[data-testid="workspace-root-path"]');
        await expect
            .poll(async () => samePath(await rootPathInput.inputValue(), addDir), {
                timeout: LONG_TIMEOUT_MS,
                message: `点「使用此目录」后根行不再是所选目录：期望 ${addDir}`,
            })
            .toBe(true);

        // V2: execution-mode cards read the real preflight result.
        const mxcStatus = page.locator('[data-testid="workspace-execution-mxc-status"]');
        const mxcCard = page.getByTestId("workspace-execution-mode-mxc");
        let expectedExecutionMode: "windows-mxc" | "windows-host" = "windows-mxc";
        const preflightResponse = await apiRequest.post(
            `${CP_URL}/api/v1/workspaces/capabilities/preflight`,
            {
                headers: {
                    Authorization: `Bearer ${sharedAuth}`,
                    "Content-Type": "application/json",
                },
                data: {
                    storageMode: "direct_attach",
                    hostPath: addDir,
                    executionMode: "windows-mxc",
                },
            },
        );
        expect(preflightResponse.ok(), await preflightResponse.text()).toBeTruthy();
        const mxcPreflight = (await preflightResponse.json()) as {
            available: boolean;
            reason?: string;
        };
        if (mxcPreflight.available) {
            await expect(mxcCard).toBeEnabled();
        } else {
            const unavailableReason = String(mxcPreflight.reason ?? "");
            expect(unavailableReason).toMatch(/^[A-Z0-9_]+: .+/);
            await expect(mxcStatus).toContainText(unavailableReason);
            await page.getByTestId("workspace-switch-to-host").click();
            expectedExecutionMode = "windows-host";
            const hostCard = page.getByTestId("workspace-execution-mode-host");
            await expect(hostCard).toBeEnabled();
            await hostCard.click();
            await expect(hostCard).toHaveAttribute("aria-pressed", "true");
        }
        const dockerCard = page.locator('[data-testid="workspace-execution-mode-docker"]');
        await expect(dockerCard).toBeDisabled();
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "execution-mode-cards.png"),
            fullPage: true,
        });

        // task-1165：task-957 单页化后 `workspace-execution-next` 已退役（`git grep` 在 src 0 命中），
        // 名称、风险勾选与执行后端在**同一页**，没有「下一步」。提交门是 footer 的
        // `workspace-create-submit`（`:disabled="!canSubmit"`，阻塞原因同处 `workspace-submit-blocked`，
        // task-1019/1126），风险勾选的现役落点是 `workspace-host-risk-ack`
        // （与 plan0384-mxc-unavailable.spec.ts:195 同形，不再用 accessible-name 正则匹配）。
        const submitButton = page.locator('[data-testid="workspace-create-submit"]');
        await page
            .locator('[data-testid="workspace-create-name"]')
            .fill(`Plan0384 Direct ${Date.now()}`);
        if (expectedExecutionMode === "windows-host") {
            await page.locator('[data-testid="workspace-host-risk-ack"]').click();
        }
        const selectionDebug = {
            expectedExecutionMode,
            hostStatus: await page.getByTestId("workspace-execution-host-status").innerText(),
            hostPressed: await page
                .getByTestId("workspace-execution-mode-host")
                .getAttribute("aria-pressed"),
            submitEnabled: await submitButton.isEnabled(),
        };
        test.info().annotations.push({
            type: "execution-mode-selection",
            description: JSON.stringify(selectionDebug),
        });
        await expect(submitButton, JSON.stringify(selectionDebug)).toBeEnabled();
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "confirm-summary.png"),
            fullPage: true,
        });
        // waitForRequest 必须紧贴 submit 创建：整段向导交互可能超过它的默认 5s 预算，
        // 在交互前创建会让正常慢路径冒充「没发请求」。
        const createRequest = page.waitForRequest(
            (req) => req.url().endsWith("/api/v1/workspaces") && req.method() === "POST",
        );
        await page.locator('[data-testid="workspace-create-submit"]').click();

        const request = await createRequest,
            payload = request.postDataJSON() as Record<string, unknown>;
        expect(payload.storageMode).toBe("direct_attach");
        expect(payload.executionMode).toBe(expectedExecutionMode);
        // BL-547（task-175）：PLAN-0639 M1 起 direct-attach 的 wire 形态是 roots[]
        // （roots[0].path = 主根，与 hostPath 同值），hostPath 字段已不存在（实测
        // payload.hostPath === undefined）。断言改为 roots[0].path。
        expect((payload.roots as Array<{ path: string }>)[0]?.path).toBe(addDir);
        expect(request.headers()["idempotency-key"]).toBeTruthy();

        // V8: the new workspace is selected and its environment becomes readable.
        await expect(page.locator('[data-testid="workspace-create-dialog"]')).toBeHidden({
            timeout: LONG_TIMEOUT_MS,
        });
        await page.goto(`/workspace/${seedWs}/environment`);
        await expect(page.locator('[data-testid="workspace-environment-heading"]')).toBeVisible();
    });

    test("switches the execution mode to windows-host from the environment page", async ({
        page,
        request,
    }) => {
        // Create a dedicated workspace so the switch does not disturb the shared seed.
        const switchDir = path.join(hostRoot, `xihe-e2e-0384-switch-${Date.now()}`);
        mkdirSync(switchDir, { recursive: true });
        const preflight = await request.post(`${CP_URL}/api/v1/workspaces/capabilities/preflight`, {
            headers: { Authorization: `Bearer ${sharedAuth}`, "Content-Type": "application/json" },
            data: {
                storageMode: "direct_attach",
                hostPath: switchDir,
                executionMode: "windows-mxc",
            },
        });
        expect(preflight.ok(), await preflight.text()).toBeTruthy();
        const capability = (await preflight.json()) as { available: boolean; reason?: string };
        if (!capability.available) {
            const rejected = await request.post(`${CP_URL}/api/v1/workspaces`, {
                headers: {
                    Authorization: `Bearer ${sharedAuth}`,
                    "Content-Type": "application/json",
                    "Idempotency-Key": `plan0384-switch-${Date.now()}`,
                },
                data: {
                    name: "Plan0384 Switch",
                    storageMode: "direct_attach",
                    hostPath: switchDir,
                    executionMode: "windows-mxc",
                },
            });
            const failure = await rejected.text();
            expect(rejected.status(), failure).toBe(503);
            expect(failure).toContain("DIRECT_ATTACH_UNAVAILABLE");
            expect(failure).toContain(capability.reason ?? "SANDBOX_PROBE_FAILED");
            test.info().annotations.push({
                type: "host-capability",
                description:
                    "windows-mxc is unavailable; create is fail-closed and mode-switch flow requires an MXC-capable host",
            });
            return;
        }

        const created = await request.post(`${CP_URL}/api/v1/workspaces`, {
            headers: {
                Authorization: `Bearer ${sharedAuth}`,
                "Content-Type": "application/json",
                "Idempotency-Key": `plan0384-switch-${Date.now()}`,
            },
            data: {
                name: "Plan0384 Switch",
                storageMode: "direct_attach",
                hostPath: switchDir,
                executionMode: "windows-mxc",
            },
        });
        expect(
            created.ok(),
            `switch workspace failed: ${created.status()} ${await created.text()}`,
        ).toBeTruthy();
        const wsId = String((await created.json()).id ?? "");

        seedPage(page);
        await page.goto(`/workspace/${wsId}/environment`);
        const select = page.locator('[data-testid="workspace-execution-mode"]');
        await expect(select).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        // task-803：选项文本已本地化（zh「Windows 宿主直跑」/ en「Windows host process」），
        // 不能再用 wire 值 `windows-host` 当选项名，也不能再用它断言触发器文本。
        await chooseRekaOption(page, select, /Windows 宿主直跑|Windows host process/);
        await expectRekaValue(select, /Windows 宿主直跑|Windows host process/);
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "execution-mode-switch.png"),
            fullPage: true,
        });
    });

    test("create API rejects invalid combinations and dedupes idempotency keys", async ({
        request,
    }) => {
        const headers = {
            Authorization: `Bearer ${sharedAuth}`,
            "Content-Type": "application/json",
        };
        const create = (
            body: Record<string, unknown>,
            key = `plan0384-invalid-${Date.now()}-${Math.random()}`,
        ) =>
            request.post(`${CP_URL}/api/v1/workspaces`, {
                headers: { ...headers, "Idempotency-Key": key },
                data: body,
            });

        // direct-attach requires hostPath.
        expect(
            (
                await create({
                    name: "no-path",
                    storageMode: "direct_attach",
                    executionMode: "windows-host",
                })
            ).status(),
        ).toBe(400);
        // Windows modes must not receive profile.
        expect(
            (
                await create({
                    name: "win-profile",
                    storageMode: "direct_attach",
                    hostPath: addDir,
                    executionMode: "windows-host",
                    profile: "coding",
                })
            ).status(),
        ).toBe(400);
        // Replaying the same Idempotency-Key must not create a second workspace.
        const key = `plan0384-idem-${Date.now()}`;
        const body = {
            name: `Plan0384 Idem ${Date.now()}`,
            storageMode: "direct_attach",
            hostPath: addDir,
            executionMode: "windows-host",
        };
        const first = await create(body, key);
        expect(
            first.ok(),
            `first create failed: ${first.status()} ${await first.text()}`,
        ).toBeTruthy();
        const firstId = String((await first.json()).id ?? ""),
            second = await create(body, key);
        expect([200, 201]).toContain(second.status());
        expect(String((await second.json()).id ?? "")).toBe(firstId);
    });

    // PLAN-0618：`managed_import`（docker）的两个字段校验分支。
    // 后端冻结时 `WorkspaceController.create` 在**字段校验之前**先返回 409 BACKEND_DISABLED
    // （`WorkspaceController.java:98-100` 的 `requireCreationAllowed()` 先于 hostPath/profile 校验），
    // 所以期望 400 的这两条只在 docker 后端启用时才成立 ⇒ case 级冻结，解冻时随后端一起恢复。
    test("create API validates managed_import field combinations", async ({ request }) => {
        test.skip(
            !dockerFrozenIncluded,
            dockerFrozenReason(
                "managed_import creation field validation: hostPath is rejected, and managed_import + windows execution mode is refused as an invalid v1 combination",
            ),
        );
        const headers = {
            Authorization: `Bearer ${sharedAuth}`,
            "Content-Type": "application/json",
        };
        const create = (body: Record<string, unknown>) =>
            request.post(`${CP_URL}/api/v1/workspaces`, {
                headers: {
                    ...headers,
                    "Idempotency-Key": `plan0384-managed-${Date.now()}-${Math.random()}`,
                },
                data: body,
            });

        // managed import must not receive hostPath.
        expect(
            (
                await create({
                    name: "managed-path",
                    storageMode: "managed_import",
                    hostPath: addDir,
                })
            ).status(),
        ).toBe(400);
        // managed_import + windows mode is not a valid v1 combination.
        expect(
            (
                await create({
                    name: "managed-win",
                    storageMode: "managed_import",
                    executionMode: "windows-host",
                })
            ).status(),
        ).toBe(400);
    });

    test("execution-mode switch is refused for a non-member", async ({ request }) => {
        const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
        const reg = await request.post(`${CP_URL}/api/v1/auth/register`, {
            data: { email: `plan0384-outsider-${Date.now()}@test.com`, password, name: "Outsider" },
        });
        expect([200, 201]).toContain(reg.status());
        const outsider = (await reg.json()).accessToken as string;

        const res = await request.patch(`${CP_URL}/api/v1/workspaces/${seedWs}/execution-mode`, {
            headers: { Authorization: `Bearer ${outsider}`, "Content-Type": "application/json" },
            data: { executionMode: "windows-host" },
        });
        expect(
            [403, 404],
            `non-member must not switch: ${res.status()} ${await res.text()}`,
        ).toContain(res.status());
    });

    test("reload keeps the workspace usable and a missing host directory is refused", async ({
        page,
        request,
    }) => {
        seedPage(page);
        await page.goto(`/workspace/${seedWs}/environment`);
        await expect(page.locator('[data-testid="workspace-environment-heading"]')).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await page.reload();
        await expect(page.locator('[data-testid="workspace-environment-heading"]')).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });

        const missing = await request.post(`${CP_URL}/api/v1/workspaces`, {
            headers: {
                Authorization: `Bearer ${sharedAuth}`,
                "Content-Type": "application/json",
                "Idempotency-Key": `plan0384-missing-${Date.now()}`,
            },
            data: {
                name: "Plan0384 Missing",
                storageMode: "direct_attach",
                hostPath: path.join(hostRoot, `does-not-exist-${Date.now()}`),
                executionMode: "windows-host",
            },
        });
        expect(
            missing.ok(),
            `missing directory must not silently succeed: ${missing.status()} ${await missing.text()}`,
        ).toBeFalsy();
        expect([400, 404, 409, 422, 502, 503]).toContain(missing.status());
    });

    test("add dialog stays usable on a mobile viewport", async ({ page }) => {
        await page.setViewportSize({ width: 390, height: 844 });
        seedPage(page);
        await page.goto(`/workspace/${seedWs}`);
        // Narrow viewports reach the creation entry through the Files sheet.
        await page.locator('[data-testid="workspace-toolbar-files-mobile"]').click();
        await page.locator('[data-testid="mobile-workspace-add"]').click();
        await expect(page.locator('[data-testid="workspace-create-dialog"]')).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        // task-957（545947475）后没有 storage 选择器：direct_attach 是唯一态，根目录行即入口。
        await expect(page.locator('[data-testid="workspace-root-path"]')).toBeVisible();
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "mobile-source-step.png"),
            fullPage: true,
        });
        const box = await page.locator('[data-testid="workspace-create-dialog"]').boundingBox();
        expect(box, "dialog must render").toBeTruthy();
        expect(box!.width).toBeLessThanOrEqual(390);
    });
});
