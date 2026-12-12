---
title: DEV-020 - E2E 测试策略
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 20
status: active
created: 2026-07-10
updated: 2026-11-30
doc_type: standard
---

> 2026-12-13 slim 重构：xhkit 的 e2e 车道已整体移除；本文的 `xhkit e2e ...` 命令仅作历史记录，真实栈验收改走 `mise run test:e2e:host:real:real`。

# DEV-020: E2E 测试策略

E2E 证明的是“真实进程、真实浏览器、真实传输”里至少有一条链路能走通。
它因此更慢、更容易受环境影响；绿一次只说明这一条链路通了，不等于系统完成。
单元测试管单模块逻辑，集成测试管模块间契约，这两层不能由 E2E 替代。

本册讲 E2E 的分层、断言纪律与证据要求：先选车道，再写断言，最后交出可审阅的证据。
单元与 Mock 见 DEV-022，集成见 DEV-021，运行命令总表见 DEV-045。

## 1. 三条 E2E 车道

| 层 | 入口 | 范围 | 何时使用 |
|---|---|---|---|
| mock | `test:mock` | UI 状态与路由 | 日常快车道 |
| host | `test:e2e:host` | 自举 CP / Agent / Runtime / UI | 里程碑与 L2 |
| real provider | `test:e2e:host:real` | 真实模型调用 | 专项 |

mock lane 不起后端，页面请求由 Playwright 的 `route` 拦截，所以只覆盖 UI 自身行为。
real provider lane 会真的调用模型并产生费用，只在需要真实链路时用。

host lane 每轮创建独立 PostgreSQL、构建 target、host root 与日志目录，与常驻 dev 栈互不干扰。
成功、失败、中断三种结局都要收尾，残留的栈会污染下一轮读数。
复用已有栈时用 `--persistent` 起一次，或设 `XIHE_E2E_EXTERNAL_SERVER=1` 直接接手。

## 2. 断言纪律

断言要能区分“产品坏了”和“选择器或文案变了”，所以先固定选择器，再固定断言内容。

- 选元素优先用 `data-testid`、role、`aria-*`；不用样式类，也不用层级路径。
- 文案断言取 i18n 同源常量，不手写标点敏感的字面量；加载态用不含标点的稳定前缀。
- Vue 布尔属性写 `:attr="cond || undefined"`；单测同时断言假态下属性不存在。
- redirect 路由先确认是否透传 query；能直达最终地址就不要中转。
- 弹窗确认不交给会自动关闭的组件：先取 payload，再关，再提交。

## 3. 视觉回归

基线只在 Linux 上比对。Windows 上跑出的“通过”等于没比对，报告必须写“Linux lane 未跑”。

截图文件名与所在目录都带时间戳，每轮一个目录，不覆盖上一轮。
证据的审阅维度见 DEV-011 §11，问题分档见同册 §7：每份证据至少四行，写清“维 + 现象 + 读数 + 分档”。

## 4. 运行与排障

```powershell
mise run test:e2e:host:real
pnpm exec playwright test --config e2e/playwright.config.ts --workers=4 <spec…>
mise run test:e2e:fixtures
```

- `XIHE_UI_PORT` 必须显式设置，且不能落在 12630 到 12633：这段区间是 stack-1 上 UI、CP、Agent、Runtime 的端口。
- 不必先停 dev 栈，host lane 的构建 target 是隔离的。
- host lane 失败先看 `.tmp/` 下的日志，再看 teardown 反查结果。
- 整条用例默认关闭自动重试；失败后由操作者决定是否重跑，避免把不稳定失败刷成 flaky。

## 5. 夹具与漂移

fake LLM 只证明受控 provider 的行为，不能替代真实链路。
mode 门控的 spec 必须有夹具前提，否则 skip 会腐烂成“报表像通过”。

另有两条标注要求：

- E2E 里的 in-page fetch 必须标 `fixture-only` 或 `read-only`，或进 allowlist。
- 块注释里不得出现通配路由的星号斜杠组合，否则会提前闭合注释。

## 6. 证据

每轮 E2E 证据单独归档，按 `<日期>-<批次>/` 命名：

```text
README.md          # 结论与四行以上审阅
readings.json      # 机器读数
shots/             # 截图
logs/              # 失败日志与 teardown 反查
```

README 要回答四个问题，缺一项就只剩“有人跑过”：

- 这是哪一轮、哪个 commit。
- 用什么视口。
- 通过、失败、跳过各多少。
- Linux lane 是否真跑过。
