# `packages/ui/e2e` 车道说明

本文件登记 `e2e/` 的车道级口径：分母、标记、公共桩、门与运行方式。包级规则见 [`../AGENTS.md`](../AGENTS.md)。

车道分三类，由 `e2e/playwright.config.ts` 的 `testMatch` 决定：`e2e/mock/*.spec.ts`、`e2e/real/*.spec.ts`、
`e2e/headed/*.spec.ts`。默认 UI 端口是 `12750`（非栈段），Playwright 自己起 `pnpm dev`，
除非显式设 `XIHE_E2E_EXTERNAL_SERVER=1`。

## 1. 「产品文案/IA 覆盖」的分母

分母只有一个数：`expected` 计数 − `[mock-self]` 计数。

- `expected` 与 `skipped` 取 `mise run test:mock` 合并出的 `e2e/.mock-report.json` 实际计数。
  登记基线文件已随之删除（手工维护的计数只会和真实报告漂移，没有第二份真源可比）。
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
node -e "const r=require('./e2e/.mock-report.json');const c=r.counts??r;console.log('expected='+c.expected,'skipped='+c.skipped)"
(Select-String -Path e2e/mock/*.spec.ts -Pattern '\[mock-self\]' -AllMatches).Count
```

## 2. mock 报告

`mise run test:mock` 就是一次 `playwright test`（mock profile），报告由该次运行直接写到 `e2e/.mock-report.json`
（此前「分 3 片跑再合并」的仓外 runner 已退役：支撑它的两个消费方——test-budget 门与 mock 基线计数门——都已在 2026-12 的精简中删除）。
计数门（`E_MOCK_BASELINE_DRIFT`）与它依赖的登记基线文件都已在 2026-12 的精简中移除：
增量证据只由 `test:mock` 自己产出的报告承担，不再有「手写数字对不对」这一层。
- 只跑子集也会写自己的报告（`.mock-report.subset.json`）。命令行传 `--reporter` 会顶掉 config 的
  JSON reporter，此时报告不会更新，读到的仍是旧文件。

## 3. 公共桩：工作台一进来就会打的读面

文件树是右栏 `files` 面板，工作台外壳一挂载就会打若干读面；缺桩的表现是**假红**而不是缺功能。

- 仓库状态 `GET /api/v1/workspaces/{id}/git-status`：桩在 `e2e/mock/helpers/auth.ts` 的
  `setupMockAuth()` 里（`{isRepository:false, entries:[]}`）。它的消费方是仓库状态读面
  （`src/preview/mock/api-routes-workspace.ts:147` 有形状出处），不是已下线的「变更」面板。
- 所以**工作台 spec 必须走 `setupMockAuth()`**；自己拼 `page.route` 的用例要同批补这条桩。
- 缺桩的症状：请求落到 `**/api/v1/**` 的 404 兜底，`page-failures` 三通道门把整条用例判红，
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

## 全量 mock 车道：耗时预算 ≤10 分钟

全量（`mise run test:mock`）必须压在这条预算内，口径是**固定的**：

- `--workers=4`（`mise.toml` 的 `[tasks."test:mock"]` 已固化）：281 个用例串行要 29.5 分钟，
  4 worker 实测 **6.1 分钟**；提高并行度前先确认单机内存（本机 32 逻辑核 / 31 GB 可到 8）。
- **一次只跑一个车道**：`workers` 并行只在同一份 dev server 内共享模块图；跨车道并发会各自编译，
  反而拖慢并制造首帧假红（2026-12-14 实测：四车道并跑时 `page.goto` 30s 超时成片出现）。
- 需要更快就**分片**：按 `XIHE_UI_PORT`（每片不同端口）与 `XIHE_MOCK_OUTPUT_DIR` 隔离，
  每片 `--shard=i/N`；4 片实测可到 2 分钟内，但要求机器空闲且各片产物目录互不覆盖。
- 优化用的取证开关：`XIHE_MOCK_OUTPUT_DIR` 隔离产物、`--output` 隔离 Playwright artifact 目录；
  历史上并发车道互相清 `test-results/` 曾造成 `browserContext.close ENOENT` 假失败。
