// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)
import path from "node:path";
import { mkdirSync } from "node:fs";
import { test, expect } from "@playwright/test";
import type { APIRequestContext } from "@playwright/test";
import {
    ensureAgentWorkspaceBinding,
    evidenceDir,
    registerJourneyUser,
    sendChat,
    waitForControlPlaneAgentReady,
} from "./helpers/journey";
import {
    createWorkspaceSessionWithPrincipal,
    provisionWorkspaceAgentPrincipal,
} from "./helpers/agent-principal";
import { openContextPanel } from "../helpers/context-panel";
import { LONG_TIMEOUT_MS, TEST_TIMEOUT_MS } from "../timeouts";

const RUNTIME_URL = `http://localhost:${process.env.XIHE_RUNTIME_PORT || "12633"}`;
// Runtime inbound credential (CP→Runtime), carried in X-Runtime-Inbound-Token
// (runtime_auth.rs:11,104-116). No default: the public dev token is rejected by
// the Runtime security gate and the stack generates a distinct secret.
const RUNTIME_INBOUND_TOKEN = process.env.XIHE_RUNTIME_INBOUND_TOKEN ?? "";
const EVIDENCE_DIR = evidenceDir("plan-0340-context-sources");

/**
 * U1 source summary + U2 rules-updated toast (host browser).
 * Refresh runs before Agent dispatch, so U2 fires even if the stream fails.
 */
test.describe("@host PLAN-0340 U1/U2 context sources", () => {
    test.describe.configure({ mode: "serial" });
    test.setTimeout(TEST_TIMEOUT_MS);

    let sharedAuth: string, sharedWs: string;

    test.beforeAll(async ({ request }) => {
        mkdirSync(EVIDENCE_DIR, { recursive: true });
        const ctx = await registerJourneyUser(request, "plan-0340");
        sharedAuth = ctx.authToken;
        sharedWs = ctx.workspaceId;
    });

    async function writeAgents(request: APIRequestContext, body: string): Promise<void> {
        const res = await request.post(
            `${RUNTIME_URL}/internal/v1/runtime/workspaces/${sharedWs}/files/write/AGENTS.md`,
            {
                headers: { "X-Runtime-Inbound-Token": RUNTIME_INBOUND_TOKEN },
                data: Buffer.from(body, "utf8"),
            },
        );
        expect(res.ok(), `write AGENTS.md failed ${res.status()}`).toBeTruthy();
    }

    test("U1 metadata remains visible in one real host sample", async ({ page, request }) => {
        await writeAgents(request, `# Workspace rules\nBe concise.\n`);
        const principalId = await provisionWorkspaceAgentPrincipal(
            request,
            { accessToken: sharedAuth, workspaceId: sharedWs },
            { name: "ContextSourcesFixture", actions: ["read", "write"] },
        );
        // rebind the Agent to this spec's workspace before the chat.
        await ensureAgentWorkspaceBinding(sharedWs);
        await waitForControlPlaneAgentReady(request, { Authorization: `Bearer ${sharedAuth}` });

        await page.addInitScript((t) => localStorage.setItem("xihe-token", t), sharedAuth);
        await page.addInitScript(
            (raw) => localStorage.setItem("xihe-user", raw),
            JSON.stringify({ workspaceId: sharedWs }),
        );
        await page.addInitScript(
            (ws) => localStorage.setItem("xihe-workspace", JSON.stringify(ws)),
            { id: sharedWs, name: "Default Workspace" },
        );

        await page.goto("/workbench/" + sharedWs, { waitUntil: "load" });
        await createWorkspaceSessionWithPrincipal(page, principalId);

        // First run: refresh runs before Agent dispatch → U2 toast for created AGENTS.
        await sendChat(page, "Hello for plan-0340 context sources U1.");

        // `ContextSourcesU1` lives in the dock `context` tab, so the
        // U1 toggle only exists once the panel is open (summary row = entry point).
        await openContextPanel(page);
        const toggle = page.locator('[data-testid="u1-toggle"]');
        await expect(toggle, "U1 toggle visible").toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "u1-toggle.png"),
            fullPage: false,
        });

        await toggle.click();
        const body = page.locator('[data-testid="u1-body"]');
        await expect(body).toBeVisible();
        await expect(body).toContainText("AGENTS.md");
        const bodyText = (await body.innerText()) || "";
        expect(bodyText, "U1 must not leak rules body").not.toContain("Be concise.");
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "u1-expanded.png"),
            fullPage: false,
        });

        const style = await toggle.evaluate((el) => {
            const cs = getComputedStyle(el);
            return { display: cs.display, fontSize: cs.fontSize, color: cs.color };
        });
        expect(style.display).not.toBe("none");
        expect(Number.parseFloat(style.fontSize)).toBeGreaterThan(0);
    });
});
