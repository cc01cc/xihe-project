// lane: visual — 2026-12-09 富文本用例内嵌视觉断言已带 profile 标记，文件级 lane 注释只声明归属。
// lane 说明（T-2318 逐测试标注，先例 ui-health.spec.ts:112）：「settings config page」「dialogs
// remain closable」两条纯行为用例带 profile 标记（MCP 路由经 f743b1b1a 迁移后未真栈复跑，档2）；
// 前两条用例内嵌视觉断言（helpers/visual.ts 非 linux 平台 skip）故不标注。
// 分类证据：internal/A03-xihe/evidence/2026-11-16-host-spec-lane/classification.md
import { generateE2EPassword } from "./helpers/password";
import { gotoWorkspaceWithChat } from "./helpers/chat";
import { test, expect } from "@playwright/test";
import type { Page } from "@playwright/test";
import { expectPlatformScreenshot } from "../helpers/visual";
import { ensureWorkspace } from "./helpers/workspace";
import {
    createSessionWithPrincipal,
    provisionWorkspaceAgentPrincipal,
} from "./helpers/agent-principal";

const SHARED_PASSWORD = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();

const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;

test.describe("Mobile Viewport (390x844)", () => {
    test.use({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2 });

    let authToken = "",
        authWorkspaceId = "";

    test.beforeAll(async ({ request }) => {
        const r = await request.post(`${CP_URL}/api/v1/auth/register`, {
            data: {
                email: `mobile-${Date.now()}@test.com`,
                password: SHARED_PASSWORD,
                name: "Mobile",
            },
        });
        const body = await r.json();
        authToken = body.accessToken;
        authWorkspaceId = await ensureWorkspace(request, body.accessToken);
        // On mobile the conversation column is unmounted (WorkspaceView `v-if="sessionId"`),
        // so the chat FAB only renders once a Session exists. Seed one through the same
        // contract the product now enforces (task-106 / 0623): the session must belong to an
        // explicit workspace and resolve a bound principal + provider defaults. The old
        // bare `POST /api/v1/sessions {}` silently 400s (no principal / provider), leaving
        // no session and therefore no FAB — a fixture drift, not a product defect.
        const agentAuth = { accessToken: authToken, workspaceId: authWorkspaceId };
        const principalId = await provisionWorkspaceAgentPrincipal(request, agentAuth, {
            name: "MobileAgent",
        });
        await createSessionWithPrincipal(request, agentAuth, {
            principalId,
            title: "Mobile session",
            workspaceId: authWorkspaceId,
        });
    });

    async function assertNoHorizontalOverflow(page: Page) {
        const overflow = await page.evaluate(() => {
            const doc = document.scrollingElement;
            return doc ? doc.scrollWidth - doc.clientWidth : 0;
        });
        expect(overflow).toBeLessThanOrEqual(2);
    }

    test("login page renders within mobile viewport", async ({ page }) => {
        await page.goto("/login", { waitUntil: "load" });
        await page.waitForTimeout(800);
        await assertNoHorizontalOverflow(page);
        await expectPlatformScreenshot(page, "mobile-login.png");
    });

    test("chat page input area stays on screen on mobile", async ({ page }) => {
        await page.addInitScript((t) => localStorage.setItem("xihe-token", t), authToken);
        await gotoWorkspaceWithChat(page);

        const textarea = page.locator("textarea"),
            box = await textarea.boundingBox();
        expect(box).not.toBeNull();
        expect(box!.y + box!.height).toBeLessThanOrEqual(844);
        expect(box!.x + box!.width).toBeLessThanOrEqual(392);

        await assertNoHorizontalOverflow(page);
        await expectPlatformScreenshot(page, "mobile-chat.png");
    });

    // (a) demote — task-2166：两条窄屏纯 UI 断言已迁到 mock 车道；真栈保留本文件
    // 前两条 login/chat health smoke，不再重复采集移动端设置/Sheet 布局。
});
