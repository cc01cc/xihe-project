// UI 基线真机**审计**（不是门禁）。
// 判据口径来自真机读数（六类缺陷）；读数与不合规项都以附件/JSON 留证，**默认不判红**——
// 基线的用途是发现形态偏差，不该用"某条旧断言还没修"去卡发布。
// 需要一次性回归比对时设 `UI_BASELINE_STRICT=1` 恢复硬失败（见 `runner.ts#auditStep`）。
// lane: 真栈基线 / 取证 —— 无 XIHE_E2E_PROFILE（profile=all）时经 `node scripts/e2e-real-stack.mjs --stack <n>`
// 直跑，需要真栈登录态（.local/dev/admin-password）。不进 host 车道（grep /@host/，T-2318 口径）：一次登录后
// 串行拍 3 视口 × 2 主题共 6 屏并写读数 JSON / 截图，属基线取证，不是 host 回归用例。
// timeout-exempt: 一次登录后串行测 3 视口 × 2 主题（6 屏）逐屏读数，需跨多次页面装载
// 本文件只保留 Playwright 测试声明与入口。流程实现分在同目录 `ui-baseline/`：
//   - contracts.ts           判据常量、读数类型、路径与格式化
//   - runner.ts 内的准备段    登录、会话发现 / 打开、SSE 横幅清零、主题读数落盘
//   - layout-reader.ts       帧门 + 顶带 / composer / 主列布局读数
//   - sidebar-reader.ts      ⑥E2' 锚点与 ⑥E4① 会话计数同帧取样
//   - focus-reader.ts        ④ 键盘焦点链读数
//   - assert-layout.ts       ①顶带 ②composer ③居中 / 死区
//   - assert-focus.ts        ④焦点环与 token
//   - assert-dock.ts         ⑤右栏开合与已退役面板图标
//   - assert-sidebar.ts      ⑥左栏命中区、常驻入口、计数与 rail 态
//   - assert-workspace-routes.ts ⑥E1' 设置 / 成员路由可达性
//   - runner.ts              一主题 × N 视口的串行矩阵编排
import { test } from "@playwright/test";
import { THEMES, VIEWPORTS, WIDE_VIEWPORTS } from "./ui-baseline/contracts";
import { runMatrix } from "./ui-baseline/runner";

for (const theme of THEMES) {
    test(`UI 基线 · ${theme} · 3 视口 × 6 类断言`, async ({ page }, testInfo) => {
        test.slow();
        await runMatrix(page, theme, testInfo, VIEWPORTS);
    });
}

// 宽屏档（2560×1440）默认不注册：默认仍是 3 个视口 × 2 主题，审计发现随附件留证。
// 需要时 `UI_BASELINE_WIDE=1 pnpm exec playwright test …` 临时把这些用例带进来，读数写同一份 red-before.json。
if (process.env.UI_BASELINE_WIDE === "1") {
    test.describe("UI 基线 · 宽屏档 2560（UI_BASELINE_WIDE=1）", () => {
        for (const theme of THEMES) {
            test(`UI 基线 · ${theme} · 2560 宽屏 × 6 类断言`, async ({ page }, testInfo) => {
                test.slow();
                await runMatrix(page, theme, testInfo, WIDE_VIEWPORTS);
            });
        }
    });
}

// 待用户确认：「容器 tab 出现在设置页」待真机取证，取回前不写断言；该条并入顶带判据（同一条 settings-summary 带）。
test("设置页顶带（A4/F1）待 task-78 取证", async () => {
    // 文件级 test.fixme(true, …) 会把整份 spec 全标 skipped（实测），所以 fixme 放进测试体内：
    // 声明照常收集（--list 3 条），运行时跳过并带理由，等读数取回再落断言。
    test.fixme(
        true,
        "A4/F1 设置页顶带口径待 task-78 真机取证（D-1907 F1 未定）：取回读数前禁止在此写断言，见 task-102 F-5",
    );
});

test.describe("DEV-011 17.4 未保存状态与离开策略（task-176）", () => {
    // 六条 @host 未保存状态/离开策略断言不依赖真栈。
    // 组件级判据由 `useDraftLeaveGuard` / `SettingsDomainView.dirty` /
    // `AgentPrincipalDetailDrawer.spec.ts` 持有；不在此重造夹具。
});
