import { expect } from "@playwright/test";
import type { BaselineViewportContext } from "./contracts";

export async function runWorkspaceRouteAssertions(ctx: BaselineViewportContext): Promise<void> {
    const { page, tag } = ctx;
    // ⑥E1'（路由可达性）：只在 1920 屏、且**截图之后**做 —— page.goto 会毁掉页面状态，
    // 放在截图前会把 1920 基线图拍成设置页。只验 router 已注册的两条目标路由能打开。
    const wsMatch = /\/workbench\/([^/?#]+)/.exec(page.url());
    const wsId = wsMatch?.[1] ?? null;
    if (!wsId) return;

    const settingsPath = `/workbench/${wsId}/settings?tab=config`;
    await page.goto(settingsPath, { waitUntil: "load" });
    expect
        .soft(
            page.url(),
            `${tag} ⑥E1' 配置工作区页不可达（实测 ${page.url()}，期望含 ${settingsPath} 归属卡 task-73 E1'）`,
        )
        .toContain(`/workbench/${wsId}/settings`);
    // task-150（`DSD-1515`）：设置/成员只从**工作区页导航**进入 ⇒ 导航项必须在场。
    // 口径：整页 goto 后壳层要等工作区 hydrate 才挂导航，故用有界 waitFor（非即时 isVisible），
    // 与文件内其它「短步探针」同型；超时仍按 false 记账，不改变失败语义。
    const settingsNavVisible = await page
        .locator('[data-testid="workspace-nav-settings"]')
        .first()
        .waitFor({ state: "visible", timeout: 8000 })
        .then(() => true)
        .catch(() => false);
    expect
        .soft(
            settingsNavVisible,
            `${tag} ⑥E1' 工作区页导航缺「设置」项（实测 visible=${settingsNavVisible}；task-150 起设置页只能从工作区页导航进入）`,
        )
        .toBe(true);
    const membersPath = `/workbench/${wsId}/members`;
    await page.goto(membersPath, { waitUntil: "load" });
    expect
        .soft(
            page.url(),
            `${tag} ⑥E1' 成员页不可达（实测 ${page.url()}，期望含 ${membersPath} 归属卡 task-73 E1'）`,
        )
        .toContain(`/workbench/${wsId}/members`);
    const membersNavVisible = await page
        .locator('[data-testid="workspace-nav-members"]')
        .first()
        .waitFor({ state: "visible", timeout: 8000 })
        .then(() => true)
        .catch(() => false);
    expect
        .soft(
            membersNavVisible,
            `${tag} ⑥E1' 工作区页导航缺「成员」项（实测 visible=${membersNavVisible}；task-150 起成员页只能从工作区页导航进入）`,
        )
        .toBe(true);
    // task-150 / DSD-1515：工作区配置入口从导航面板区头删除后不得再常驻。
    // 旧决策追溯检查 D-1907/C-1 的断言锚点就是下一句的开头。
    const configEntryCount = await page
        .locator('[data-testid^="sidebar-workspace-config"]')
        .count();
    expect
        .soft(
            configEntryCount,
            `${tag} ⑥E1' 工作区配置入口不常驻（实测 ${configEntryCount}，期望 0；DSD-1515 已删 sidebar-workspace-config，归属卡 task-150 / task-176）`,
        )
        .toBe(0);
}
