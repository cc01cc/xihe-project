# `packages/ui/e2e` 车道说明

本文件登记 `e2e/` 的车道级口径：分母、标记、公共桩、门与运行方式。包级规则见 [`../AGENTS.md`](../AGENTS.md)。

车道分三类，由 `e2e/playwright.config.ts` 的 `testMatch` 决定：`e2e/mock/*.spec.ts`、`e2e/real/*.spec.ts`、
`e2e/headed/*.spec.ts`。默认 UI 端口是 `12750`（非栈段），Playwright 自己起 `pnpm dev`，
除非显式设 `XIHE_E2E_EXTERNAL_SERVER=1`。

## 1. 「产品文案/IA 覆盖」的分母

分母只有一个数：`expected` 计数 − `[mock-self]` 计数。

- `expected` 与 `skipped` 从 `e2e/mock-baseline.json` 的 `counts` 读，那是登记基线。
- `collected`（`expected` + `skipped`）不是分母：skipped 用例没在证明任何覆盖，算进去只会让分母虚高。
- 若某个 skip 其实在跑断言，正确做法是先去掉 skip 让它进 `expected`，而不是改分母口径。

`[mock-self]` 只有一型：**页面自洽**。判定要有两条证据：

1. `goto()` 指向 preview 页（`/preview*.html` 或 `/__ui-preview`）；
2. 期望字面量在 `src/preview/**` 有 `file:line`，且在 `src/**`（排除 `src/preview/**`）零命中。

分界不是「数据从哪来」，而是**产品侧有没有第二处能独立产生这个值**。
桩给一段文案、产品原样渲染，断言的是渲染行为，不算 `[mock-self]`；
只有当断言值只存在于 mock 稿面、产品改坏了也照样绿，才是 `[mock-self]`。

不算 `[mock-self]` 的常见误判：

- 断言**数据内容**（聊天正文、技能名、资源名、计数）由桩提供：属数据渲染验证；
- `expect(value, "说明")` 的第二个参数是失败消息，不是期望值；
- 期望值在产品源码里以字符串拼接/插值形式存在（如「实例层继承自」由前缀加层名拼出）：
  它仍受产品文案约束，不标。

标记写在用例标题最前面（`test("[mock-self] …")`）或文件头（`// [mock-self] <理由 + 来源 file:line>`）。
两种都算，同一用例只写一处；新增 preview 稿面用例必须当批标注。

复算（在 `packages/ui` 下）：

```powershell
node -e "const s=require('./e2e/mock-baseline.json').counts;console.log('expected='+s.expected,'skipped='+s.skipped)"
(Select-String -Path e2e/mock/*.spec.ts -Pattern '\[mock-self\]' -AllMatches).Count
```

## 2. mock 基线门

`mise run test:mock` 先分 3 片跑 mock 车道，合并成 `e2e/.mock-report.json`，再跑
`check:mock-baseline`（实现在 `packages/xhkit/src/gates/check-mock-baseline.mts`）。

- 判据：报告计数与 skip 标题要跟 `e2e/mock-baseline.json` 一致，不一致即 `E_MOCK_BASELINE_DRIFT`。
- 计数自跟随：`failed=0` 时就地改写 `counts.expected/skipped`；`failed≠0` 时一个字都不写，仍按 drift 判红。
- 报告过期判红：报告早于 spec 的最近一次提交，或 spec 处于未提交/脏状态，即 `E_STALE_REPORT`（exit 2）。
  一级只看 mtime 只会标"可疑"，二级按提交状态定性才判红。
- 因此「改了 spec 但没提交」跑不出绿门。要绿就先提交再重跑全量；`--allow-stale-report` 是显式接受，
  必须写明理由。
- 只跑子集也会写自己的报告（`.mock-report.subset.json`）。命令行传 `--reporter` 会顶掉 config 的
  JSON reporter，此时报告不会更新，门读到的是旧文件。

## 3. 公共桩：待提交 tab 会打 git-status

文件树是右栏 `files` 面板。打开「变更」面板的「待提交」tab 时，`WorkspaceChangesPanel.vue` 会发
`GET /api/v1/workspaces/{id}/git-status`。

- 桩在 `e2e/mock/helpers/auth.ts` 的 `setupMockAuth()` 里（`{isRepository:false, entries:[]}`）。
- 所以**工作台 spec 必须走 `setupMockAuth()`**；自己拼 `page.route` 的用例要同批补这条桩。
- 缺桩的症状是**假红**：请求落到 `**/api/v1/**` 的 404 兜底，`page-failures` 三通道门把整条用例判红，
  而正文断言往往全过。排查时先看 `[page-failures]` 那行，再看断言。
- 同一类公共桩还有两处：`mock-test.ts` 的 `auth/bootstrap-status`、`auth.ts` 的 `scheduled-tasks` 列表。
  新增工作台端点桩时同步这一节。

`page-failures` 的三条通道是 console error、未捕获 `pageerror`、`>= 400` 响应；
有意为之的错误响应用 `allow` 正则逐条放行，不要整体跳过判据。

## 4. 全局导航点击可靠性

`e2e/mock/nav-click-reliability.spec.ts` 钉住 rail 的点击行为：

- 点模块行**一次**就落地，且页面上不存在 `global-rail-menu-*` 节点；
  打开期间 `body.pointerEvents` 必须是 `auto`（不读 reka 内部字段）。
- 展开态点模块行右缘 14px（旧 chevron 区）必须导航：右缘仍属于整行导航按钮，行内没有独立热区。
- 同一个事件循环内连点两个模块，最终 URL = **最后一次**点击目标。
- 无工作区上下文时点「消息」落在 `/notifications`，不因审批 409 弹回工作台。

用例用原始指针坐标点击（`page.mouse.click`，不做 actionability 重试），读数才等于"用户真的点了一下"。
这些是浏览器合成行为（指针屏蔽、命中区、同 tick 双点击），jsdom 下不存在，所以必须在真浏览器跑。

```powershell
cd packages/ui
pnpm test:e2e:nav-click      # 单跑本 spec（无头默认）
pnpm test:e2e                # 全量 e2e，本 spec 已含在 testMatch 内
$env:XIHE_E2E_HEADED="1"; pnpm test:e2e:nav-click   # 需目视时显式开有头
```

## 5. 链路自证与车道隔离

mock 车道跑 `e2e/chain-proof.setup.ts`：`resolveExpectedChain()` 先定期望链路
（`XIHE_E2E_EXPECT_CHAIN` 优先，否则由 `XIHE_UI_MOCK_API` 推导），`globalSetup` 用真实请求自证，
不一致直接判红。`XIHE_UI_MOCK_API` 由 `webServer.env` 显式写入，不靠调用者的 shell。

`reuseExistingServer: false` 是刻意的：复用会让测试跑在别人服务器/别人 worktree 的代码上却报本车道读数。

并发车道要隔离产物：`XIHE_MOCK_REPORT_FILE` 换报告文件，`XIHE_MOCK_OUTPUT_DIR` 换 artifact 目录
（共用一个 `test-results/` 会互删，失败信息里不会有任何断言，伪装成测试失败）。

`XIHE_E2E_PROFILE=host|compose` 按 `@host` 标记筛选车道；默认 `all`。
