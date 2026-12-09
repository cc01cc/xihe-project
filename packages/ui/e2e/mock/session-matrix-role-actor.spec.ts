/**
 * PLAN-0658 role/actor 组：三角色渲染（M4）与 TO 收件人（M3）合并。
 *
 * 覆盖清单：
 *  - M4 OWNER/VIEWER 渲染矩阵与只读用户 chat 可达；
 *  - M3 TO 候选 = 未停用 + 有名字 + 非自己的真人行，Esc 关闭且不误提交。
 *
 * 断言口径：UI 候选列表内容、chip 文本与角色可见性；wire 面由 real-lane R2 覆盖。
 */
import { type Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { setupMockParticipants } from "./helpers/session-matrix";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const SESSION_ID = "test-session";

async function openSettings(page: Page): Promise<void> {
    await page.goto(`/workbench/${WORKSPACE_ID}/settings`);
    await expect(page.getByTestId("workspace-settings-page"), "settings page mounts").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
}

test.describe("会话矩阵 M4 — 三角色渲染", () => {
    test("OWNER：一级成员页可见，设置页管理动作区可见", async ({ page }) => {
        await setupMockAuth(page); // 默认 workspaceRole = OWNER
        await setupMockSessions(page, { sessions: [] });
        // task-236（M4-3）：成员提升为一级页 —— OWNER 在 /members 看到成员面板本体。
        await page.goto(`/workbench/${WORKSPACE_ID}/members`);
        await expect(
            page.getByTestId("workspace-members-page"),
            "members page visible for OWNER",
        ).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
        await expect(page.getByTestId("ws-members-panel")).toBeVisible();
        await openSettings(page);
        await expect(
            page.getByTestId("ws-settings-edit"),
            "manage block visible for OWNER",
        ).toBeVisible();
    });

    test("VIEWER：成员页不渲染成员列表，管理动作区不出现", async ({ page }) => {
        // task-163：`workspace` 是 seed 字段，管不到 /me/permissions（那里此前恒 WS_OWNER）
        // ⇒ 必须同时给 workspaceRole/workspaceAdmin，否则 VIEWER 用例拿到的仍是 OWNER。
        // task-176：VIEWER 必须**成组**表达 —— 单点压 `workspaceRole`/`workspaceAdmin` 挡不住
        // `canWorkspaceAdmin` 的第一条短路（`isAdmin` = `capabilities.isInstanceAdmin`，夹具默认 true），
        // 而清空 caps 又会踩 `workspaceAdminOf` 缺失。`viewer` 预设三处同时自洽。
        await setupMockAuth(page, {
            workspace: { workspaceRole: "VIEWER" },
            capabilitiesPreset: "viewer",
        });
        await setupMockSessions(page, { sessions: [] });
        // task-236（M4-3）：设置页无成员 tab、无管理动作区；直进成员页也不渲染列表（不发明 403 页）。
        await openSettings(page);
        await expect(
            page.getByTestId("ws-settings-tab-members"),
            "VIEWER must not see a settings members tab",
        ).toHaveCount(0);
        await expect(
            page.getByTestId("ws-settings-edit"),
            "VIEWER has no manage block",
        ).toHaveCount(0);
        await page.goto(`/workbench/${WORKSPACE_ID}/members`);
        await expect(
            page.getByTestId("ws-members-panel"),
            "VIEWER must not see the members panel",
        ).toHaveCount(0);
    });

    test("VIEWER 仍能进入 chat 面（角色门不误伤只读用户）", async ({ page }) => {
        // task-163：`workspace` 是 seed 字段，管不到 /me/permissions（那里此前恒 WS_OWNER）
        // ⇒ 必须同时给 workspaceRole/workspaceAdmin，否则 VIEWER 用例拿到的仍是 OWNER。
        // task-176：VIEWER 必须**成组**表达 —— 单点压 `workspaceRole`/`workspaceAdmin` 挡不住
        // `canWorkspaceAdmin` 的第一条短路（`isAdmin` = `capabilities.isInstanceAdmin`，夹具默认 true），
        // 而清空 caps 又会踩 `workspaceAdminOf` 缺失。`viewer` 预设三处同时自洽。
        await setupMockAuth(page, {
            workspace: { workspaceRole: "VIEWER" },
            capabilitiesPreset: "viewer",
        });
        await setupMockSessions(page, {
            sessions: [{ id: "viewer-session", title: "Viewer Chat" }],
        });
        await page.goto(`/workbench/${WORKSPACE_ID}/session/viewer-session`);
        await expect(page.getByTestId("chat-input"), "composer available for VIEWER").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
    });
});

async function openComposer(page: Page): Promise<void> {
    await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`);
    await expect(page.getByTestId("chat-input"), "composer mounts").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
}

test.describe("会话矩阵 M3 — TO 收件人候选", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "Matrix M3" }] });
        await setupMockParticipants(page, SESSION_ID);
    });

    test("TO 候选 = 未停用 + 有名字 + 非自己的真人行", async ({ page }) => {
        await openComposer(page);
        const field = page.getByTestId("to-targets-input");
        await expect(field, "TO field renders").toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await field.fill("e");
        const menu = page.getByTestId("to-targets-menu");
        await expect(menu, "TO typeahead opens").toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        // 现行判据（InputArea.vue:321-325）：未停用 + 有 displayName + 非自己的真人行。
        await expect(menu.getByText("Agent Alpha"), "enabled agent offered").toBeVisible();
        await expect(menu.getByText("Agent Beta"), "enabled agent offered").toBeVisible();
        await expect(menu.getByText("Member Two"), "other human offered").toBeVisible();
        await expect(menu.getByText("Viewer Three"), "other human offered").toBeVisible();
        await expect(menu.getByText("Owner One"), "caller's own human row excluded").toHaveCount(0);
        await expect(menu.getByText("Agent Retired"), "disabled agent never offered").toHaveCount(
            0,
        );
    });

    // task-897：原「默认预选 PRIMARY，单选取而代之」随「代发身份」入口整块退役
    // （`InputArea.vue:586-587` 说明 D-1882③ / task-55；`:280` `toTargetIds` 空初值）。
    // 按 D-1930 删除该用例，不改成「初始为空」的同名异义壳。

    test("清空输入后 Esc 关闭候选面（不误提交）", async ({ page }) => {
        await openComposer(page);
        const field = page.getByTestId("to-targets-input");
        await field.fill("Agent");
        await expect(page.getByTestId("to-targets-menu")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await field.press("Escape");
        await expect(page.getByTestId("to-targets-menu")).toBeHidden({
            timeout: EXPECT_TIMEOUT_MS,
        });
        // RecipientField.vue:188-196：Esc 只关候选面、不 commit 输入 token；默认 TO 为空 ⇒ 仍 0 个 chip。
        await expect(page.getByTestId("to-targets-chip"), "no accidental commit").toHaveCount(0);
    });
});

