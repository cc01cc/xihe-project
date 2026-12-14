/**
 * role/actor 组：三角色渲染与 TO 收件人合并。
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
        // 成员是一级页 —— OWNER 在 /members 看到成员面板本体。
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
        // `workspace` 是 seed 字段，管不到 /me/permissions（那里此前恒 WS_OWNER）
        // ⇒ 必须同时给 workspaceRole/workspaceAdmin，否则 VIEWER 用例拿到的仍是 OWNER。
        // VIEWER 必须**成组**表达 —— 单点压 `workspaceRole`/`workspaceAdmin` 挡不住
        // `canWorkspaceAdmin` 的第一条短路（`isAdmin` = `capabilities.isInstanceAdmin`，夹具默认 true），
        // 而清空 caps 又会踩 `workspaceAdminOf` 缺失。`viewer` 预设三处同时自洽。
        await setupMockAuth(page, {
            workspace: { workspaceRole: "VIEWER" },
            capabilitiesPreset: "viewer",
        });
        await setupMockSessions(page, { sessions: [] });
        // 设置页无成员 tab、无管理动作区；直进成员页也不渲染列表（不发明 403 页）。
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
        // `workspace` 是 seed 字段，管不到 /me/permissions（那里此前恒 WS_OWNER）
        // ⇒ 必须同时给 workspaceRole/workspaceAdmin，否则 VIEWER 用例拿到的仍是 OWNER。
        // VIEWER 必须**成组**表达 —— 单点压 `workspaceRole`/`workspaceAdmin` 挡不住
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
        // 现行判据（`input-area/useRecipientTargets.ts:35-39`）：非 GUARD + 未停用 + 有 displayName
        // + 非自己的真人行。**GUARD 不在 TO 候选里**：它是固定系统资产，model intent 不可改，
        // 选作收件人只会吃到 `GUARD_MODEL_INTENT_IMMUTABLE`；它仍留在名册里供归属展示
        // （CC 旁听仍可选它，见本文件「CC 可多人」用例）。原断言把 GUARD 当普通人类收件人，属语义陈旧。
        await expect(menu.getByText("Agent Alpha"), "enabled agent offered").toBeVisible();
        await expect(menu.getByText("Agent Beta"), "enabled agent offered").toBeVisible();
        await expect(menu.getByText("Member Two"), "other human offered").toBeVisible();
        await expect(
            menu.getByText("Viewer Three"),
            "GUARD is not a selectable TO target",
        ).toHaveCount(0);
        await expect(menu.getByText("Owner One"), "caller's own human row excluded").toHaveCount(0);
        await expect(menu.getByText("Agent Retired"), "disabled agent never offered").toHaveCount(
            0,
        );
    });

    // 「默认预选 PRIMARY，单选取而代之」随「代发身份」入口一起不存在
    // （`InputArea.vue:586-587`；`:280` `toTargetIds` 空初值）。
    // 不再保留该用例，也不改成「初始为空」的同名异义壳。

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

// ── M2 抄送交互 ────────────────────────────────────────────────────────
// 覆盖：CC 展开、多选/移除、停用主体缺席、TO/CC 互斥、@ 自动入抄送与抑制、无客户端上限。

async function openCcComposer(page: Page): Promise<void> {
    await page.goto(`/workbench/11111111-1111-4111-8111-111111111111/session/${SESSION_ID}`);
    await expect(page.getByTestId("chat-input"), "composer mounts").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
}

/** 展开抄送栏（默认收起为「抄送 +」按钮）。 */
async function expandCc(page: Page): Promise<void> {
    const expand = page.getByTestId("cc-expand");
    if (await expand.isVisible().catch(() => false)) {
        await expand.click();
    }
    await expect(page.getByTestId("cc-bar"), "CC bar expanded").toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

/** 在抄送输入框里选一个候选（点菜单项，避开键盘焦点竞争）。 */
async function pickCc(page: Page, query: string): Promise<void> {
    const field = page.getByTestId("cc-input");
    await field.fill(query);
    const menu = page.getByTestId("cc-menu");
    await expect(menu, `CC typeahead opens for "${query}"`).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await menu.getByRole("option").first().click();
    await expect(menu, "CC menu closes after pick").toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
}

test.describe("会话矩阵 M2 — 抄送交互", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "Matrix M2" }] });
        await setupMockParticipants(page, SESSION_ID);
    });

    test("抄送栏默认收起，展开后出现输入与候选", async ({ page }) => {
        await openCcComposer(page);
        await expect(page.getByTestId("cc-bar"), "CC bar collapsed by default").toHaveCount(0);
        await expandCc(page);
        await expect(page.getByTestId("cc-input")).toBeVisible();
    });

    test("多选 chips：连续选两个 → 两枚 chip，移除一枚后剩一枚", async ({ page }) => {
        await openCcComposer(page);
        await expandCc(page);
        await pickCc(page, "Member");
        await expect(page.getByTestId("cc-chip"), "first CC chip").toHaveCount(1, {
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(page.getByTestId("cc-chip").first()).toContainText("Member Two");
        await pickCc(page, "Viewer");
        await expect(page.getByTestId("cc-chip"), "multi-select appends a second chip").toHaveCount(
            2,
            { timeout: ACTION_TIMEOUT_MS },
        );
        await page.getByTestId("cc-chip-remove").first().click();
        await expect(page.getByTestId("cc-chip"), "one chip removed").toHaveCount(1, {
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(page.getByTestId("cc-chip").first()).toContainText("Viewer Three");
    });

    test("停用主体不出现：打 Retired 只有空态，候选里没有它", async ({ page }) => {
        await openCcComposer(page);
        await expandCc(page);
        const field = page.getByTestId("cc-input");
        await field.fill("Retired");
        await expect(page.getByTestId("cc-empty"), "no candidate for a disabled agent").toBeVisible(
            { timeout: ACTION_TIMEOUT_MS },
        );
        await expect(page.getByTestId("cc-menu")).toHaveCount(0);
        await field.fill("");
        await field.fill("A");
        const menu = page.getByTestId("cc-menu");
        await expect(menu, "candidates render for a live query").toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(menu.getByText("Agent Retired")).toHaveCount(0);
    });

    test("TO/CC 互斥：抄送候选排除「发送」栏当前选中者", async ({ page }) => {
        await openCcComposer(page);
        const toField = page.getByTestId("to-targets-input");
        await toField.fill("Agent Alpha");
        await expect(page.getByTestId("to-targets-menu")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await toField.press("Enter");
        await expect(page.getByTestId("to-targets-chip").first()).toContainText("Agent Alpha");
        await expandCc(page);
        const ccField = page.getByTestId("cc-input");
        await ccField.fill("Alpha");
        await expect(page.getByTestId("cc-empty"), "TO selection excluded from CC").toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
    });

    test("@ 自动入抄送 + 手动移除抑制 + 清草稿后恢复", async ({ page }) => {
        await openCcComposer(page);
        const input = page.getByTestId("chat-input");
        await input.fill("@Member");
        const mentionMenu = page.getByTestId("chat-input-trigger-menu");
        await expect(mentionMenu).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await mentionMenu.getByText("Member Two").click();
        await expect(page.getByTestId("cc-chip"), "@ mention auto-added to CC").toHaveCount(1, {
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(page.getByTestId("cc-chip").first()).toContainText("Member Two");
        await page.getByTestId("cc-chip-remove").first().click();
        await expect(page.getByTestId("cc-chip"), "manually removed").toHaveCount(0, {
            timeout: ACTION_TIMEOUT_MS,
        });
        await input.press("End");
        await input.type(" 补充");
        await expect(
            page.getByTestId("cc-chip"),
            "suppressed @ must not auto-re-add while the draft keeps it",
        ).toHaveCount(0, { timeout: ACTION_TIMEOUT_MS });
        await input.fill("");
        await input.fill("@Member");
        await expect(mentionMenu).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await mentionMenu.getByText("Member Two").click();
        await expect(
            page.getByTestId("cc-chip"),
            "suppression resets once the @ left the draft",
        ).toHaveCount(1, { timeout: ACTION_TIMEOUT_MS });
    });

    test("无客户端上限：连续三枚 chip 不报错", async ({ page }) => {
        await openCcComposer(page);
        await expandCc(page);
        await pickCc(page, "Member");
        await pickCc(page, "Viewer");
        const toField = page.getByTestId("to-targets-input");
        await toField.fill("Agent Beta");
        await expect(page.getByTestId("to-targets-menu")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await toField.press("Enter");
        await pickCc(page, "Agent Alpha");
        await expect(page.getByTestId("cc-chip"), "three chips allowed client-side").toHaveCount(
            3,
            {
                timeout: ACTION_TIMEOUT_MS,
            },
        );
    });
});
