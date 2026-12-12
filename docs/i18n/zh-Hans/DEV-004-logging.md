---
title: DEV-004 - 日志系统
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 4
created: 2026-06-03
status: active
updated: 2026-12-12
doc_type: standard
---

# DEV-004: 日志系统

日志同时服务三个目的：排障、安全审计和运行观测。三者对字段、保留与脱敏的要求不同，因此羲和把运行日志、AUDIT JSONL 与数据库审计分开存放。

排障时先定位文件，再按字段追链路，最后检查脱敏与扫描门。

## 1. 各模块写到哪里

四个模块各有独立的日志实现，落点不同，先按下表定位文件。

```text
XIHE_LOG_LEVEL
├── UI       → Vite logLevel + 浏览器 logger
├── CP       → Logback (logback-spring.xml)
├── Agent    → Python logging / structlog
└── Runtime  → tracing
```

| 模块 | 默认输出 | 位置 |
|---|---|---|
| CP | 控制台加文件 | `logs/cp.log` |
| Agent | 控制台加文件 | `logs/agent.log` |
| Runtime | 控制台加文件 | `logs/runtime.log` |
| UI | console 加 IndexedDB | 浏览器本地 |

日志目录按栈隔离：detached 栈写在 `.xihe-stacks/<n>/logs/`，前台 `mise run dev` 的位置以启动输出为准。

## 2. 级别配置

级别由环境变量给出，分模块变量优先，未设置时回落到 `XIHE_LOG_LEVEL`。

| 变量 | 作用 |
|---|---|
| `XIHE_LOG_LEVEL` | 全局默认 |
| `XIHE_LOG_LEVEL_UI` | UI 级别 |
| `XIHE_LOG_LEVEL_CP` | CP 级别 |
| `XIHE_LOG_LEVEL_AGENT` | Agent 级别 |
| `XIHE_LOG_LEVEL_RUNTIME` | Runtime 级别 |

生产默认 INFO。排障可以临时调 DEBUG，但不得把 TRACE 常开。

日志级别变更不需要重启 UI；CP、Agent、Runtime 是否支持热更新，按各自实现决定。

## 3. 字段规范

结构化日志至少带这些字段：

| 字段 | 说明 |
|---|---|
| `ts` | ISO 8601 UTC |
| `level` | 级别 |
| `service` | cp / agent / runtime / ui |
| `event` | 稳定事件名 |
| `requestId` | HTTP 请求关联 |
| `sessionId` / `runId` | 会话与轮次 |
| `errorCode` | 稳定错误码 |

自由文本只作补充，不能替代 `event` 与 `errorCode`。排障时先按稳定字段检索，再读补充描述。

每条日志怎么写见 §7。

## 4. 安全红线

- token、密码、API key、Authorization 头、cookie 一律不进日志。
- 用户正文只在必要面记录，并且默认截断与脱敏；审计不存原文。
- 日志泄露扫描用 `node scripts/scan-log-secrets.mjs`。
- 读取失败即失败；不得把扫描器崩溃当通过。
- 关联 ID 必须显式透传，不依赖跨线程 MDC 继承。

## 5. 运行日志与审计

审计日志和运行日志是两个不同的产品面：

| 面 | 存储 | 用途 |
|---|---|---|
| 运行日志 | 文件或 stdout | 排障 |
| AUDIT JSONL | 文件 | 安全事件 |
| `audit_logs` | PostgreSQL | durable 审计与查询 |

审计只记谁在何时对什么做了什么，不记凭据值，也不记正文。

## 6. Telemetry

UI telemetry 中继默认关闭。启用时必须同时满足四条：

- 有明确的 sink 与保留策略；
- 不采集正文与凭据；
- 有采样与关闭开关；
- 关闭时行为与未接入一致。

## 7. 写日志的规则

- 先定 `event` 名，再写消息。
- 一条日志只表达一件事。
- 错误日志必须带 `errorCode` 和可操作的下一步。
- 高频路径用采样或降级，不在循环里打 INFO。
- 不把异常堆栈当唯一信息；补一行能让人读懂结论的说明。

## 8. 采集与指标

采集与指标遵守三条边界：

- 外部采集器只读文件或 stdout，不改应用行为。
- Prometheus 只暴露聚合值，不用用户可控字符串做 label；高基数 label 必须审查，必要时改用固定桶。
- `/actuator/prometheus` 与 `/metrics` 的归属以各模块配置为准。

## 9. 排障入口

按现象定位到第一个该看的日志面。

| 场景 | 先看 |
|---|---|
| 起栈失败 | `logs/<service>.err.log` 与 readiness 探针 |
| 聊天 503 | CP `llmReady` 与 Agent readiness |
| SSE 断流 | CP `SseEmitterManager` 日志与 UI `chatTransport` |
| 工具拒绝 | `tool_exec_denied`、审计与 invocation |
| 日志疑似泄露 | `scan-log-secrets.mjs` 与脱敏规则 |
