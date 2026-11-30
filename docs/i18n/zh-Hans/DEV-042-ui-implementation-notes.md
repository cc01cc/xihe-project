---
title: DEV-042 - UI 实现约定与陷阱
category: dev-guide
sidebar_order: 42
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-27
updated: 2026-11-30
doc_type: standard
---

# DEV-042: UI 实现约定与陷阱

> 定位：UI 实现侧约定、反例与可复算判据。
> 架构见 DEV-010，检查清单见 DEV-011，工程门见 DEV-041。
> 规则以 `packages/ui/AGENTS.md` 为准；本文不另立第二份执行入口。

## 1. 组件与栈

- 优先栈内组件：reka-ui + shadcn-vue vendor 层。
- 不新增第三方 UI 库；确需引入先评估退出成本。
- vendor 组件只判不修；上游对齐问题在 in-house 侧解决。
- Select/Tab 等 reka patch 已退役；用上游行为 + 本地封装。

## 2. 单测稳定性

| 陷阱 | 做法 |
|---|---|
| singleton composable mock | 用 `vi.mock` 工厂返回同一实例 |
| async 组件 | 用稳定替身，不在断言里等真实异步 |
| 定时器 | 用 fake timers，并显式 flush |
| 全局状态 | 每例清理 store 与 localStorage |
| 文案断言 | 取 i18n 同源常量，不手写字面量 |

测试失败先区分「实现错」与「夹具错」；不要靠加 retry 掩盖。

## 3. 异步与懒加载

- 动态 import 只用于路由级或真实按需场景。
- 组件内不 await 不可控的外部状态。
- Suspense 替身必须有稳定 fallback testid。
- 卸载后回调必须检查 `isUnmounted` 或作用域。

## 4. Dock 与主列

- 两栏容器是 main / right；右栏只在 `dockOpen` 时渲染。
- 宽度几何唯一 owner 是 `useWorkspaceLayout.ts`。
- 分隔条键盘事件与 a11y 语义不可缺。
- 移动端用 activeColumn 切换可见性，不造第三栏。

## 5. 截图与自审

- 钉 commit 拍；固定视口；真实数据或跑通读写的 mock。
- 每批截图独立目录；不覆盖历史。
- 审阅结论至少四行，带维度与分档。
- Windows 上视觉基线未比对，报告必须写 Linux lane 未跑。

## 6. 错误面

- 错误码进默认折叠的技术详情；正文给动作。
- 不让用户读原始 Problem 或堆栈。
- 空态与错误态分开；404 不落成空列表。
- 重试按钮只在真能重试时显示。

## 7. 交付证据

脏树不得作为交付证据；先提交或写清 WIP。
批次比对用同一 lease 与同一 HEAD；跨窗口读数不可直接比。

证据目录：

```text
evidence/<日期>-<批次>/
  README.md
  shots/
  readings.json
  probe.mjs
```

## 8. 设置信息架构

全局设置只有实例/用户两层；工作区设置在各工作区内部。
分层选择器必须显示继承项与生效来源层。
锁死面不渲染档位控件；只显示当前值与锁定人。

## 9. 验收清单

- [ ] 组件只引用栈内库。
- [ ] 单测无跨例状态残留。
- [ ] dock 宽度与键盘行为符合 DEV-010。
- [ ] 截图有 README 与分档。
- [ ] 错误面不泄露实现细节。
- [ ] 证据记录 commit、视口与 lane。
