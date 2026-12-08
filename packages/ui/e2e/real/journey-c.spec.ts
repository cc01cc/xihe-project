// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import { existsSync, mkdirSync, readFileSync } from "node:fs";
import path from "node:path";
import { generateE2EPassword } from "./helpers/password";
import { awaitLatestChatRunCompleted, ensureAgentWorkspaceBinding } from "./helpers/journey";
import { test, expect } from "@playwright/test";
import type { Page } from "@playwright/test";
import { ensureWorkspace } from "./helpers/workspace";
import { LONG_TIMEOUT_MS } from "../timeouts";

const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;
// e2e-host passes XIHE_WORKSPACE_HOST_ROOT to the runtime process but not to
// the Playwright process; the playwright env does carry XIHE_E2E_RUN_ID, and
// the runner's root is always <project>/.tmp/e2e-host/<run-id> (e2e-host.mjs:48).
const HOST_ROOT =
    process.env.XIHE_WORKSPACE_HOST_ROOT ??
    (process.env.XIHE_E2E_RUN_ID
        ? path.resolve(process.cwd(), "../../.tmp/e2e-host", process.env.XIHE_E2E_RUN_ID)
        : path.resolve(process.cwd(), "../../.xihe-workspaces"));
const LLM_MODE = process.env.XIHE_E2E_LLM_MODE ?? "mock";
const EVIDENCE_DIR = path.resolve(process.cwd(), "../../.local/evidence/journey-c");

// PLAN-292 Journey C spec: post-290 debts with hard Host evidence.
//   T6  — image preview via binary-safe read_file_range (no LLM needed)
//   H2  — >500-char write_file approval lands via argumentsHash matching
//   C1-C3 — refresh mid-approval recovers banner + modal; decide still works
// H2/C tests need the deterministic fake LLM marker mode:
//   XIHE_E2E_LLM_MODE=write_file mise run test:e2e:host -- e2e/real/journey-c.spec.ts
// They self-skip under other modes.
test.describe("@host Journey C — post-290 hash/preview/recovery", () => {
    test.describe.configure({ mode: "serial" });

    // PLAN-290 constraint: the Agent keeps ONE MCP workspace binding per process
    // — every test must share a single registered user/workspace (journey-a did
    // the same). Unique file names keep the runs independent.
    let sharedAuth: string, sharedWs: string, sharedHeaders: Record<string, string>;

    test.beforeAll(async ({ request }) => {
        const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
        const reg = await request.post(`${CP_URL}/api/v1/auth/register`, {
            data: { email: `journey-c-${Date.now()}@test.com`, password, name: "JourneyC" },
        });
        expect([200, 201], `register failed: ${reg.status()} ${await reg.text()}`).toContain(
            reg.status(),
        );
        const auth = await reg.json();
        sharedAuth = auth.accessToken;
        sharedWs = await ensureWorkspace(request, auth.accessToken);
        sharedHeaders = {
            Authorization: `Bearer ${auth.accessToken}`,
            "Content-Type": "application/json",
        };
    });

    function seedPage(page: Page, token: string, wsId: string) {
        page.addInitScript((t) => localStorage.setItem("xihe-token", t), token);
        page.addInitScript(
            (raw) => localStorage.setItem("xihe-user", raw),
            JSON.stringify({ workspaceId: wsId }),
        );
        page.addInitScript((ws) => localStorage.setItem("xihe-workspace", JSON.stringify(ws)), {
            id: wsId,
            name: "Default Workspace",
        });
    }

    // 新建对话 switches sessions asynchronously and clears the input — keep the text
    // filled until the send button reflects this exact input (event-driven poll, no
    // millisecond-timescale refill loop).
    async function sendChat(page: Page, text: string) {
        const input = page.locator('[data-testid="chat-input"]');
        const send = page.locator('[data-testid="chat-send-button"]');
        await expect
            .poll(
                async () => {
                    const current = await input.inputValue().catch(() => "");
                    if (current !== text) await input.fill(text).catch(() => undefined);
                    const value = await input.inputValue().catch(() => "");
                    return value === text && (await send.isEnabled().catch(() => false));
                },
                { timeout: LONG_TIMEOUT_MS, intervals: [250, 500, 1000, 2000] },
            )
            .toBe(true);
        // Explicit proof (review round-2 evidence): the async new-chat session switch must
        // not clear the input between the poll succeeding and the click.
        await expect(input).toHaveValue(text);
        await send.click();
    }

    test("T6: opening a raster image renders the ImagePreview via binary-safe read", async ({
        page,
    }) => {
        const authToken = sharedAuth,
            wsId = sharedWs;
        mkdirSync(EVIDENCE_DIR, { recursive: true });
        // 1x1 transparent PNG — a real binary that read_to_string cannot carry.
        // Seed it through the CP upload API so the file lands in the workspace
        // registry (a raw host-dir write never shows up in the tree).
        const png = Buffer.from(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
            "base64",
        );
        const imageName = `journey-c-image-${Date.now()}.png`;
        const up = await page.request.post(
            `${CP_URL}/api/v1/workspaces/${encodeURIComponent(wsId)}/files/upload`,
            {
                // multipart boundary must set its own Content-Type — no JSON header here.
                headers: { Authorization: `Bearer ${authToken}`, "X-Workspace-Id": wsId },
                multipart: { file: { name: imageName, mimeType: "image/png", buffer: png } },
            },
        );
        expect(up.status(), `upload failed: ${up.status()} ${await up.text()}`).toBe(200);

        seedPage(page, authToken, wsId);
        await page.goto("/workbench/" + wsId, { waitUntil: "load" });
        // The tree renders via the reka-ui Tree primitive (ARIA tree/treeitem),
        // not the legacy FileTreeNode div — select by role.
        const node = page.getByRole("treeitem", { name: imageName });
        await expect(node, "image file appears in the tree").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await node.click();

        const preview = page.locator('[data-testid="workspace-image-preview"]');
        await expect(preview, "ImagePreview branch reachable via base64 read").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "t6-image-preview.png"),
            fullPage: false,
        });
    });

    test("H2: >500-char write_file approves and lands the FULL content (argumentsHash)", async ({
        page,
        request,
    }) => {
        test.skip(
            LLM_MODE !== "write_file",
            "requires XIHE_E2E_LLM_MODE=write_file fake LLM marker mode",
        );
        // PLAN-0369: rebind the Agent when this spec's workspace differs from the
        // previously bound one (no-op when it already matches).
        await ensureAgentWorkspaceBinding(sharedWs);
        const authToken = sharedAuth,
            wsId = sharedWs,
            headers = sharedHeaders;
        mkdirSync(EVIDENCE_DIR, { recursive: true });
        const hostDir = path.join(HOST_ROOT, wsId),
            fileName = `journey-c-big-${Date.now()}.md`;
        // >500 chars single line: forces the approval preview truncation that used
        // to 409 after approval (PLAN-290 §7 grant-vs-preview debt).
        const content = Array.from(
            { length: 30 },
            (_, i) => `XIHE grant hash probe line ${i} with deterministic padding 0123456789.`,
        ).join(" ");
        expect(content.length).toBeGreaterThan(500);

        seedPage(page, authToken, wsId);
        await page.goto("/workbench/" + wsId, { waitUntil: "load" });
        const chatInput = page.locator('[data-testid="chat-input"]');
        await expect(chatInput).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        const modal = page.locator('[data-testid="modal-content"]');

        await chatInput.fill(`XIHE-E2E-WRITE ${fileName} ${content}`);
        await page.locator('[data-testid="chat-send-button"]').click();
        await expect(modal, "approval modal for large write_file").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "h2-modal-truncated.png"),
            fullPage: false,
        });
        await modal.locator('[data-testid="approval-approve"]').click();
        await expect(modal).toBeHidden({ timeout: LONG_TIMEOUT_MS });

        const approvedPath = path.join(hostDir, fileName);
        await expect
            .poll(
                async () => {
                    try {
                        return readFileSync(approvedPath, "utf8");
                    } catch {
                        return "";
                    }
                },
                {
                    message: `expected ${approvedPath} to contain the full content`,
                    timeout: LONG_TIMEOUT_MS,
                },
            )
            .toContain(content);
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "h2-after-approve.png"),
            fullPage: false,
        });

        await awaitLatestChatRunCompleted(request, headers);
    });

    test("C1-C3: refresh mid-approval recovers banner + modal; decide still lands", async ({
        page,
        request,
    }) => {
        test.skip(
            LLM_MODE !== "write_file",
            "requires XIHE_E2E_LLM_MODE=write_file fake LLM marker mode",
        );
        // PLAN-0369: rebind the Agent when this spec's workspace differs from the
        // previously bound one (no-op when it already matches).
        await ensureAgentWorkspaceBinding(sharedWs);
        const authToken = sharedAuth,
            wsId = sharedWs,
            headers = sharedHeaders;
        mkdirSync(EVIDENCE_DIR, { recursive: true });
        const hostDir = path.join(HOST_ROOT, wsId),
            fileName = `journey-c-recover-${Date.now()}.md`;
        const content = "recovered after refresh";

        seedPage(page, authToken, wsId);
        await page.goto("/workbench/" + wsId, { waitUntil: "load" });
        const chatInput = page.locator('[data-testid="chat-input"]');
        await expect(chatInput).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        const modal = page.locator('[data-testid="modal-content"]');

        // Wait for the previous test's run to fully finish server-side — its
        // LangGraph teardown races the next send with CHAT_IN_PROGRESS (409).
        await awaitLatestChatRunCompleted(request, headers);
        await sendChat(page, `XIHE-E2E-WRITE ${fileName} ${content}`);
        await expect(modal, "approval modal before refresh").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });

        // C1: hard refresh kills the SSE. The pending approval must re-render
        // (SSE replay path) — history-loaded messages carry no runId, so the
        // recovery banner stays silent here; the GET run status + tri-state
        // banner cover the SSE-error path (chat store unit tests).
        await page.reload({ waitUntil: "load" });
        const modal2 = page.locator('[data-testid="modal-content"]');

        // C2/C3: the pending approval is re-renderable and the decision lands.
        await expect(modal2, "pending approval re-rendered after refresh").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "c1-recovered-modal.png"),
            fullPage: false,
        });
        await modal2.locator('[data-testid="approval-approve"]').click();
        await expect(modal2).toBeHidden({ timeout: LONG_TIMEOUT_MS });
        await expect
            .poll(
                async () => {
                    try {
                        return readFileSync(path.join(hostDir, fileName), "utf8");
                    } catch {
                        return "";
                    }
                },
                { message: "post-recovery approve must land the file", timeout: LONG_TIMEOUT_MS },
            )
            .toContain(content);
    });

    test("C2-reject: recovered approval can be rejected with a terminal outcome", async ({
        page,
        request,
    }) => {
        test.skip(
            LLM_MODE !== "write_file",
            "requires XIHE_E2E_LLM_MODE=write_file fake LLM marker mode",
        );
        // PLAN-0369: rebind the Agent when this spec's workspace differs from the
        // previously bound one (no-op when it already matches).
        await ensureAgentWorkspaceBinding(sharedWs);
        const authToken = sharedAuth,
            wsId = sharedWs,
            headers = sharedHeaders;
        mkdirSync(EVIDENCE_DIR, { recursive: true });
        const hostDir = path.join(HOST_ROOT, wsId),
            fileName = `journey-c-reject-${Date.now()}.md`;

        seedPage(page, authToken, wsId);
        await page.goto("/workbench/" + wsId, { waitUntil: "load" });
        const chatInput = page.locator('[data-testid="chat-input"]');
        await expect(chatInput).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        const modal = page.locator('[data-testid="modal-content"]');

        await awaitLatestChatRunCompleted(request, headers);
        await sendChat(page, `XIHE-E2E-WRITE ${fileName} should never be written`);
        await expect(modal).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await page.reload({ waitUntil: "load" });
        const modal2 = page.locator('[data-testid="modal-content"]');
        await expect(modal2, "approval modal re-rendered after refresh").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await modal2.locator('[data-testid="approval-reject"]').click();
        await expect(modal).toBeHidden({ timeout: LONG_TIMEOUT_MS });
        await expect(
            page.locator("text=APPROVAL_REJECTED").first(),
            "terminal APPROVAL_REJECTED visible",
        ).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "c2-after-reject.png"),
            fullPage: false,
        });
        expect(
            existsSync(path.join(hostDir, fileName)),
            "rejected write must not create host file",
        ).toBe(false);
    });
});
