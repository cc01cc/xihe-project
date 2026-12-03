---
title: DEV-011 - XH UI 视觉检查清单与判据
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 11
created: 2026-05-31
updated: 2026-12-03
status: active
doc_type: standard
---

# DEV-011: XH UI 视觉检查清单与判据

本篇只保留 XH 产品 delta。通用六维、交互模态、WCAG 2.2 AA、布局与断点、内容与 i18n、
动效与预览、业务/AI 状态、证据分级、风险分类与 audit playbook 以根池 `ui-review` skill 为唯一入口。
本文不复制这些通用判据，也不把某一张截图当成规范。

## 1. 入口与边界

- 任何 UI 审查先读 `ui-review`：六维判据、证据分层、停止条件与常见反例都在根 skill。
- 本文只回答 XH 特有的事：层级、Chat/SSE/审批、actualSource、移动断点、token/组件、首装/凭据/日历/任务验收。
- 旧 `DEV-011` 的通用章节（注意力预算、六维、证据门槛等）已迁至 `ui-review`；历史 `§` 编号不再稳定，引用请用主题名。
- 通用判据缺口回写 `ui-review`；XH 产品语义缺口回写本文或 `spec/ui/`。
- 截图只证明状态呈现；点击结果、请求、持久化与权限必须用真实栈验证。
- 不用 mock 绿、旧批次结论或文案声明代替真实链路证据。

## 2. 层级与唯一入口

- 层级固定为 **工作台 > 工作区 > 会话**。
- 工作台是全局 picker，不是工作区页签；实例层/用户层配置只在设置区。
- 工作区根页可以显示会话索引，不显示具体会话内容；具体会话只在 `session/:sessionId` 子路由
  （当前 `/workbench/:workspaceId/session/:sessionId`）。
- 首页是产品唯一入口：每个合法页面都必须有可见、可理解、可键盘聚焦的控件可达。
- 不得要求手输 URL、依赖书签、开发者知识或历史深链；外部深链可以存在，但不能是唯一入口。
- 返回、面包屑、关闭、取消都要有明确出口；移动端、抽屉、弹窗、侧栏、下拉和权限受限用户同样成立。
- 路由清单应带 `entryFromHome` 与点击路径；headed E2E 从首页逐层点击，不用 `page.goto` 直达代替。
- 不得为了“可达”添加隐藏按钮或调试入口。

## 3. ChatRun/SSE/审批

- Chat SSE 的 `done` 只结束当前 run，不关闭持久 Session SSE。
- 重连必须单飞；不得重复创建 ChatRun，也不得把重连提示当成新消息。
- 同一 Agent/run 的状态独立播报；禁止全局共用一个 spinner 或 live region。
- `dispatch_unknown` 不表示 approved；先刷新 pending/run status，再决定是否允许重新决策。
- Approval Modal 关闭不自动 reject；approve/reject/save 必须有明确 decision label。
- 审批错误保留 request/run 关联和可执行恢复路径，不能只显示“失败”。
- 工具调用/命令 running 态按行级状态表达；完成态用短切换，不掩盖状态事实。

## 4. actualSource（日历实际视图）

- 实际视图接受并按来源展示 `human_confirmed`、`agent_reported`、`linked_run`、`system_observed`。
- `confirmedByUserId` / `confirmedAt` 只是 `human_confirmed` 的来源元数据，不是进入实际视图的门槛。
- 用户自建/编辑内容立即生效，不再要求二次确认。
- Agent 与系统记录不得被强制改写成人类确认；UI 用来源标签/筛选表达可信等级，不阻断展示。
- 计划/实际的时间权威在日历，状态权威在对应领域对象；UI 不得从接受状态、文件或会话自动推断 actual。
- 日历改期/取消必须同步重排或取消提醒；重复事件用 `occurrence_key` 去重。

## 5. 移动断点与触控

- XH 断点：767 / 1023 / 1024。
- ≤767px 不挂载对话列；会话经 MobileChatSheet 进入，文件树用 Sheet，编辑器全屏。
- 390px 抽屉/Sheet 必须可开、可关、可点、可返回；焦点不得逃到底层页面。
- 移动触控目标不小于 44×44；桌面按通用无障碍基线执行。
- 任何断点都不得出现页面级横向溢出；折叠后必须有可回入口。
- 发布截图口径另见宣发卡，不用开发断点读数代替。

## 6. Token、组件与状态

- 颜色、间距、圆角、焦点环、选中态使用 XH token；禁止私定色值和 `transition: all`。
- 组件优先 `reka-ui` 与 `src/components/ui/` vendor 层；不能回答“现成组件为什么不能用”才允许新增。
- 图标优先 `@lucide/vue`；动态图标不用 `i-lucide-*` CSS 类。
- Chat/tool/diagnostic/artifact 使用既有 `MessagePart`/`ToolCall` 类型；不改 wire 字段。
- 状态通道、注意力预算、动效档位与对比度阈值按 `ui-review` 的组件/字阶参考执行；XH 只保留 token 映射。
- 新动效必须有 reduced-motion 覆盖；状态不能只靠动画或颜色表达。

## 7. UI 问题分类与证据

固定检查五类，不再临时拼清单：

- (a) UI 问题：布局、层级、遮挡、溢出、对齐、视觉状态、动效、响应式。
- (b) 信息冗余：重复标题/说明/状态/按钮/同一动作多入口。
- (c) 信息缺失：当前上下文、权限、下一步、空态原因、错误影响、必要字段。
- (d) 按钮不足：应有主操作/次操作/恢复操作缺失，或只能靠 URL/内部 API 完成。
- (e) 提示不足或过度：危险操作无解释，或普通操作被反复弹窗/提示淹没。

- 提示要给可执行恢复路径，不泄露内部术语。
- 每条问题至少写：路由/元素 + 现象 + 判据 + 分档（P0/P1/P2）+ 证据级别。
- 证据分层 L0 静态、L1 DOM/computed、L2 真实交互/网络、L3 视觉/性能；低层不得代替高层。
- 真实栈优先；mock 只做确定性分支；证据必须绑定同一 HEAD，脏树不取读数。

## 8. 首装、凭据、日历、任务验收

- 首装：从首页可完成 onboarding；`PROVIDER_REQUIRED` 等阻塞错误必须在界面可见并给出下一步。
- 凭据：reveal 与 manage 分离；明文查看单独权限/审批/审计；日志和 UI 不回显 secret。
- 日历：计划/实际双视图可切换；实际视图按来源展示；时区、参与者、visibility、refs 可见。
- 任务：`blocked` 是派生状态；完成只在 CAS 从 `in_progress` 到 `done` 时生效。
- 任务完成事件带 taskId、revision、completedBy、refs；不得把 blocked 当第四种持久状态。
- 自动化/触发：简单提醒用 notify_human，不强制创建 Agent/run；事件目录与 Action 以触发架构裁定为准。
- 任何“完成”都必须有真实栈读数或服务端终态证据，不能以 mock 绿或文案声明代替。

## 9. 语言与文案

- UI locale 规范值只有 `zh-Hans` 与 `en`。
- `zh-CN` 只保留在 `normalizeLocale` 输入别名；`en-US` 只作为外部输入别名。
- 除本节的别名说明外，UI 代码与测试使用规范值；`zh-CN`/`en-US` 不得出现在消息键、路由或产品文案。
- 用户文案必须走 `t()`；不得出现裸 key、硬编码整页中文或英文。
- 用户可读正文不得出现类名、shell 命令、契约文件名、`文件:行号`、接口路径、权限原子或内部票号。
- 错误文案给“发生了什么 + 怎么办”，不泄露内部术语；技术细节放默认折叠的诊断区。

## 10. 验证映射

- 通用判据/流程/反例：根池 `ui-review` skill。
- 交互状态与边界：`../../../spec/ui/interaction-model.md`。
- 无障碍 XH delta：`../../../spec/ui/accessibility.md`。
- 设计系统 XH delta：`../../../spec/ui/design-system.md`。
- 架构与工程门：`DEV-010`、`DEV-041`、`DEV-042`。
- 证据与 E2E 策略：`DEV-020`、`DEV-021`。
