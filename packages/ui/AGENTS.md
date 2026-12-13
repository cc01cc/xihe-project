# UI 包指南

## 定位与技术栈

本包是 Xihe 的 Vue 单页前端（Chat、Workspace、设置与审批）。技术版本以 `package.json` 为准（Vue、Vite、Pinia、TypeScript、Vitest、Playwright、vue-tsc、oxlint、Tailwind CSS）。

设计、契约与测试基线：
[DEV-010](../../docs/i18n/zh-Hans/DEV-010-ui-architecture.md)（UI 架构与规范）、
[DEV-020](../../docs/i18n/zh-Hans/DEV-020-e2e-test-strategy.md)（测试策略）、
[DEV-003](../../docs/i18n/zh-Hans/DEV-003-config-management.md)（配置管理）。

## 目录与命令

- `src/features/workspace/`（含 `chat/`）：Workspace 页面、Chat UI、ChatStore 与 SSE；`src/components/`、`src/composables/`、`src/stores/`、`src/types/`、`src/i18n/`：跨 feature 共享层。
- `src/**/__tests__/`：Vitest 单测；`e2e/{mock,real,headed}/`：Mock/真实/有头 E2E；`e2e/{page-objects,helpers,fixtures}/`：测试支撑。
- 本包是 XH 唯一 pnpm workspace（`pnpm-workspace.yaml` 与唯一 lock 归本目录）；运行 `pnpm install` 禁止加 `--ignore-workspace`。
- UI store 只做本地视图，不拥有 CP durable lifecycle；`../../spec/` 里的 proposed SPEC 不能当作已实现事实。

聚焦验证（全仓增量单测 `mise run test:ui:changed`，改 `e2e/fixtures/` 前先跑 `mise run test:e2e:fixtures`，本包 lint 与根 `scripts/**` lint 分开）：

```bash
pnpm run test:unit src/features/workspace/chat/__tests__/ChatPanel.spec.ts
pnpm run typecheck
pnpm run typecheck:e2e
pnpm run lint
pnpm run build
```

## 门禁与测试判据

- **typecheck 与 lint 同批**：改 `src/**` 后 `pnpm run typecheck` 必须与 `oxfmt`/`oxlint` 同批通过；`oxlint` 只 lint `<script>`，模板类型由 `vue-tsc` 承担。
- **lint 聚合器**：`pnpm run lint`（`node scripts/lint-gates.mjs`）keep-going 跑完所有门；**禁止在本文件抄门数**，以末尾汇总行为准（0 红门，oxlint 0 error）。
- **oxlint 配置**：`.oxlintrc.json` 只允许**一个** `overrides` 数组（同名键会被 JSON last-wins 静默吞掉）；
  行数档位：源码 ≤500、测试/e2e 支撑 ≤800、`src/i18n/messages/**` ≤900；`<template>` ≤500、`<style>` ≤300（`vue-block`）。
- **`test:unit` 禁写 `--`**：`pnpm run test:unit <spec…>` 后直接跟路径，传 `--` 会导致 Vitest 静默丢过滤条件跑全量；等价写法 `pnpm exec vitest run <spec>`。
- **e2e 类型门**：`pnpm run typecheck:e2e` 就是 `vue-tsc --noEmit -p tsconfig.e2e.json`；与 `typecheck:spec` 同为**零容忍**（两个基线文件都不存在，等于空基线）。
- **单测稳定性**：`CI=1` 串行 3 轮全绿且 `skipped` 恒等、耗时极差 ≤5%；顺序依赖用 `--maxWorkers=1` + `--sequence.shuffle` 至少 3 种子全绿。
- **async 组件替身**：`defineAsyncComponent` loader 必须返回 `async () => ({ __esModule: true, default: comp })`（裸 `{ default }` 会渲染空注释）；先断言子组件 `exists()` 再测业务。
- **真实浏览器红线**：焦点/键盘/弹窗/流式交互/过渡改动必须真 Playwright 验收；禁固定 `sleep`/`waitForTimeout`；覆盖移动与桌面 viewport；更新 snapshot 前必须视觉 diff review。

## 跨层、i18n 与布局不变式

- **四层同波同步**：API、SSE 事件、TS types、Pinia store、i18n 字段以 OpenAPI/inventory 为准，禁止 UI 私自重命名；跨模块改动按 `xc-cross-cutting-checklist` 对齐。
- **i18n 唯一根键与占位**：同一 locale 下 `messages/<域>.ts` 顶层键根必须全局唯一（撞根由 `flatten` 的合并即抛兜住，`pnpm run gate:i18n-key-invariant` 再从源码派生键、比对 `t()` 用法并点名到行）；Vue `t()` 禁止含 `{...}` placeholder。
- **语言切换唯一入口**：统一走 `src/i18n/locale.ts#applyLocale` 与 `useSettingsStore().setLanguage`（落 `xihe-language` raw 字符串），业务代码禁直接改 `i18n.global.locale` 或 `<html lang>`。
- **注意力预算**：按“多常用/多不可逆/多难发现”分配彩色权重（主 CTA/焦点环每屏 ≤2，危险红每屏 ≤1 仅确认态）；focus 须环形轮廓且与 hover 可区分。
- **页面高度链**：桌面 `/workspace/*` 路由页挂在 `data-testid=workspace-route-viewport`（`min-h-0 flex-1 overflow-y-auto`），会话列与 `ChatPanel` 逐层 `min-h-0`/`flex-1`，禁 `h-full` 顶出视口。
- **布局与栏宽**：全局 `xihe-layout-global` 与 `xihe-layout-ws:<id>` 由 `composables/useWorkspaceLayout.ts` 唯一维护
  （折叠态与宽度分开存，登出清理）；三处栏宽引用常量禁字面量，窄屏夹取只影响渲染不写回原值。
- **工作区上下文与 I6**：`/workspace` 无 tab 上下文时渲染 `WorkspacePicker.vue`；收到 `400 WORKSPACE_CONTEXT_CONFLICT`
  或 `409 WORKSPACE_CONTEXT_REQUIRED` 回选择面。登录响应里的 workspace 只是 fallback，不写进 tab 上下文；
  新建会话走 `POST /api/v1/workspaces/{workspaceId}/sessions`。

## 错误面与 Reka UI 陷阱

- **错误面唯一入口**：`src/lib/errorMessages.ts#presentCauseError(t, cause, fallback)`，禁止手拼 `${code}: ${detail}` 或直显 `ApiError.message`（CP 英文 detail）。
  - **诊断面**（设置页/弹窗内持久错误条）：渲染 `copy`，`code` 与 `technicalDetail` 收进默认折叠的 vendor `Collapsible`（码不删只挪）；文案要求报码时须提示展开「技术详情」。
  - **瞬时面**（toast/气泡/SSE 错误帧）：只渲染 `copy`，原文交给 `logger.warn/error`。
  - **单测判据**：断言可读文案在 + 不含错误码 + 不含 `API error \d+`；折叠态码节点未渲染、展开后出现。
- **Reka UI 陷阱**：
  - `ComboboxContent position="popper"` 触发器必须包 `ComboboxAnchor`；`CollapsibleTrigger` 自带切换禁重复绑 click。
  - `AlertDialogAction` 点击无条件关闭（会先清空 payload 导致 click handler 读 `null`）；需校验失败保窗或执行副作用时改用普通 destructive `Button` 显式控关。
  - `MenuItem` 程序化选择不由 jsdom 覆盖，用 Playwright 验。

## 设置、权限与 UI 预览工作流

- **设置信息架构**：层由 `meta.settingsLayer` 定，域宇宙以 `settingsIa.ts` 为唯一 SSOT，组页走 `SETTINGS_GROUPS`；
  来源/锁定读 `GET /config/{domain}/meta`（env 锁与管理员锁用不同徽标）；`no-atom` 与 `atom-denied`（403 卡不挂载）不混用。
- **工作区与管理员路由**：成员一级页 `/workspace/:id/members`（`?tab=members` 自动 `router.replace`）；
  管理员锁定 `/settings/config-locks` 与 Principal 授权 `/settings/principal-grants` 仅 ADMIN 可见（非 ADMIN 直链 403），
  `MANAGE_WORKSPACE_AGENTS` 必传具体 UUID 禁 `*`。
- **Session 身份与凭据**：新建 Session 显式携带 `agentPrincipalId`；连接弹窗凭据三态（`inline`/`bind`/`keep`）由 UI 保互斥；保存必须等真实 PUT 200。
- **UI 预览与交付自审**：禁止手写静态 HTML 预览稿，用真组件 + mock（`preview.html` + `src/preview/main.ts`，图标 `@lucide/vue`，零 `/api/v1/**`）；
  交付图**由 Playwright 用例产出、不许手拍**：证据图走 `e2e/helpers/visual.ts#captureEvidence`
  （`XIHE_EVIDENCE_DIR` 注入落点，路径记进 `evidence` 注解）；需要独立目录的态由 spec 自带的 env 开关出图
  （如 `sidebar-workspace-groups.spec.ts` 的 `XIHE_RAIL_SHOT_DIR`）。视觉基线走 `expectPlatformScreenshot`
  （仅 linux 比对，非 linux 记 `skipped`）。交付前按根池 `ui-review` 截图自审并留证。

## 权限边界

允许修改本包源码、测试与本包构建配置；新增依赖、破坏式 API、跨包协议变更和生产部署须先获批准。不得把 Mock E2E 当真实链路完成证据，不得提交本地截图工件或凭据。

父级指南：[`A03-xihe/AGENTS.md`](../../AGENTS.md)。
