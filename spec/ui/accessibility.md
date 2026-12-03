# UI 无障碍与键盘契约

> 契约状态：`proposed`  
> 实现状态：`partial`  
> Profile：`ui`  
> Owner：UI owner + 可访问性审查者  
> 消费者：UI 组件、E2E、人工审查者  
> 来源：PLAN-0388、DEV-010/011、UI AGENTS、现有 mock/real E2E  
> 更新日期：2026-12-03

## 范围

通用 WCAG 2.2 AA、焦点、键盘、触控、读屏、开关控制、远程控制与 reduced-motion 基线以根池
`ui-review` skill 为准。本文只冻结 XH 特有语义：Chat/SSE/审批、Workspace/Session 路由、
移动 Sheet/dock、`dispatch_unknown` 与语言切换。

## Chat 与流式状态

- Chat token/assistant update 不得抢夺用户当前 focus；自动滚动必须尊重用户 free-scrolling 状态。
- `role=status` 用于非阻塞 thinking/reconnecting 状态；错误和审批需要更强的 alert/dialog 语义。
- Tool call/result、diagnostic、artifact 必须有可读标题、状态和错误；原始大输出不得作为无界 aria 内容注入。
- 同一 Agent/run 的状态播报必须带主体；不得让多个 run 共用一个全局 live region 互相覆盖。
- Chat SSE 重连只更新连接状态，不得重复播报已完成消息。

## Approval 与 dispatch_unknown

- ApprovalModal 的 approve/reject/save actions 必须有明确 decision label；关闭 modal 不得被解释为 reject。
- `dispatch_unknown` 必须以 `role=status` 或 `role=alert` 说明“状态未确认”，焦点可到达 refresh/status action。
- 在服务端确认 pending 前，approve/reject controls 不得可操作；确认 terminal 后移除 Modal 并播报结果。
- 审批错误必须保留 request/run 关联与可执行恢复路径，不能只播报“失败”。

## 路由、Sheet 与焦点恢复

- Dialog/Sheet 的焦点陷阱、Escape 与焦点恢复按 `ui-review` 的无障碍基线执行。
- 移动端 Sheet、桌面 Sidebar/Workspace 的可访问名称和 landmark 不得因响应式隐藏而消失。
- 从首页到核心路由必须能以键盘和点击到达；返回/面包屑/关闭/取消都有可聚焦出口。
- 390px 抽屉必须可开、可关、可点、可返回；抽屉内焦点不得逃到底层页面。

## 语言与状态表达

- UI locale 规范值只有 `zh-Hans` 与 `en`；`zh-CN` 仅作为 `normalizeLocale` 的输入别名。
- 语言切换必须更新 `<html lang>` 与当前消息树；不得出现裸 key 或关键语言混用。
- light/dark/system 都必须检查文字、边框、focus ring、destructive/success/warning 的对比度。
- 颜色不是唯一状态信号；状态变化必须有文本、ARIA 或结构变化。
- `prefers-reduced-motion: reduce` 下保留状态变化和焦点逻辑，取消非必要动画和滚动过渡。

## 测试证据

- 单元测试可覆盖 aria 属性、状态分支和 store 本地视图，但不能替代真实 focus/keyboard 行为。
- Playwright real/mock 分工：mock 验证确定性分支；real 验证真实 request/response/persistence/visible result。
- 代表视口：桌面 1440px、移动 390px；异常路径至少覆盖 loading、error、reconnect、approval pending/terminal、empty 和 disabled。
- 证据分级与停止条件按根池 `ui-review` 的 audit playbook；不得用低层证据代替高层结论。

## 验证映射

- 当前 UI 事实与 E2E：PLAN-0388 `evidence/current-state.md`、`action-matrix.md`。
- M3 手动步骤：PLAN-0388 `evidence/manual-verification-runbook.md`。
- V5/V6 尚未完成，本文保持 `proposed`。
