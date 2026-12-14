// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)
import { mkdirSync } from "node:fs";
import path from "node:path";
import { test, expect } from "@playwright/test";
import {
    CP_URL,
    evidenceDir,
    getRootBranchId,
    registerJourneyUser,
    seedPage,
} from "./helpers/journey";
import {
    createSessionWithPrincipal,
    provisionWorkspaceAgentPrincipal,
} from "./helpers/agent-principal";
import { LONG_TIMEOUT_MS, TEST_TIMEOUT_MS } from "../timeouts";

const LLM_MODE = process.env.XIHE_E2E_LLM_MODE ?? "mock",
    EVIDENCE_DIR = evidenceDir("journey-d-circuit");
/**
 * CP `/internal/v1/context/**` is a run-lease surface (RunLeaseEndpointPolicy.java:27-28);
 * `CAP_INTERNAL_SERVICE` is granted only by `AgentRunTokenAuthentication.java:16`. Neither the
 * retired shared service token nor any surviving directional token can authenticate this
 * seed, so the lane stays gated until the harness can mint a per-run lease.
 */
const CONTEXT_SEED_LEASE_AVAILABLE = false;

// Recovery-band circuit surfaces as a session toast.
// Seed a fat keep-recent via internal context events, public-compact, and
// assert the warn toast + toast computed style (low-disturbance banner).
test.describe("@host Journey D — compaction circuit (U4)", () => {
    test.describe.configure({ mode: "serial" });
    test.setTimeout(TEST_TIMEOUT_MS);

    test("V3/U4: residual above recovery band opens circuit toast", async ({ page, request }) => {
        test.skip(
            LLM_MODE !== "mock" && LLM_MODE !== "overflow" && LLM_MODE !== "history-marker",
            "circuit host case is chat-only; any fake LLM mode works",
        );
        test.skip(
            !CONTEXT_SEED_LEASE_AVAILABLE,
            "CP /internal/v1/context/** needs a per-run lease; the harness cannot mint one yet",
        );

        mkdirSync(EVIDENCE_DIR, { recursive: true });
        const ctx = await registerJourneyUser(request, "journey-circuit");
        const auth = { accessToken: ctx.authToken, workspaceId: ctx.workspaceId };
        const principalId = await provisionWorkspaceAgentPrincipal(request, auth, {
            name: "JourneyCircuitFixture",
        });
        // getRootBranchId 走 GET /sessions/{id}/branches（带 ws 上下文），
        // 会话必须落在 ctx.workspaceId ⇒ 显式路径形态。
        const sessionId = await createSessionWithPrincipal(request, auth, {
            principalId,
            title: "circuit-host",
            workspaceId: auth.workspaceId,
        });
        const branchId = await getRootBranchId(request, sessionId, ctx.headers);

        const serviceHeaders = {
            // No credential is available for this lease-only surface.
            "Content-Type": "application/json",
        };
        // session.created + fat human turns so post-compact residual stays huge.
        const fat = "U4-RESIDUAL ".repeat(2500); // ~30k chars
        const seed = [
            {
                type: "session.created",
                payload: {
                    workspace_id: ctx.workspaceId,
                    user_id: "",
                    epoch_id: "e-circuit",
                    baseline_hash: "h",
                    system_messages: ["sys"],
                },
            },
            ...Array.from({ length: 20 }, (_, i) => ({
                type: "prompt.admitted",
                payload: { message: { role: "human", content: `${fat} turn=${i}` } },
            })),
        ];
        const batch = await request.post(
            `${CP_URL}/internal/v1/context/${sessionId}/events/batch`,
            { headers: serviceHeaders, data: seed },
        );
        expect(batch.ok(), `batch status=${batch.status()} ${await batch.text()}`).toBe(true);

        seedPage(page, {
            authToken: ctx.authToken,
            workspaceId: ctx.workspaceId,
            headers: ctx.headers,
        });
        const sseReady = page.waitForResponse(
            (resp) => {
                const url = new URL(resp.url());
                return (
                    resp.request().method() === "GET" &&
                    url.pathname === "/api/v1/events" &&
                    url.searchParams.get("sessionId") === sessionId
                );
            },
            { timeout: LONG_TIMEOUT_MS },
        );
        await page.goto(`/workbench/${ctx.workspaceId}/session/${sessionId}`, {
            waitUntil: "load",
        });
        await sseReady;

        // Public compact triggers applyRecoveryBand → SSE circuit open → U4 toast.
        const compact = await request.post(`${CP_URL}/api/v1/sessions/${sessionId}/compact`, {
            headers: ctx.headers,
            data: { branchId },
        });
        expect(compact.ok(), `compact status=${compact.status()} ${await compact.text()}`).toBe(
            true,
        );

        const circuitToast = page.getByText(/自动压缩已暂停|Auto-compaction paused/);
        await expect(circuitToast.first()).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        const toastEl = circuitToast.first(),
            box = await toastEl.boundingBox();
        expect(box, "circuit toast has layout box").toBeTruthy();
        expect(box!.width, "toast not zero-width").toBeGreaterThan(10);
        const styles = await toastEl.evaluate((el) => {
            const cs = window.getComputedStyle(el);
            return {
                opacity: cs.opacity,
                visibility: cs.visibility,
                color: cs.color,
                fontSize: cs.fontSize,
                ariaLabel: el.getAttribute("aria-label"),
                role: el.getAttribute("role"),
                testId: el.getAttribute("data-testid"),
            };
        });
        expect(styles.visibility).not.toBe("hidden");
        expect(Number(styles.opacity)).toBeGreaterThan(0);

        // Durable fact: context.compaction_circuit state=open via internal events.
        const eventsRes = await request.get(
            `${CP_URL}/internal/v1/context/${sessionId}/events?afterSequence=0`,
            { headers: serviceHeaders },
        );
        if (eventsRes.ok()) {
            const body = await eventsRes.text();
            expect(body).toContain("context.compaction_circuit");
            expect(body).toContain("open");
        }

        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "u4-circuit-open.png"),
            fullPage: true,
        });
    });
});
