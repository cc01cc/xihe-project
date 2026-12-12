---
title: DEV-021 - 集成测试策略
category: dev-guide
sidebar_order: 21
lang: zh-Hans
sidebar_group: "开发指南"
doc_type: standard
created: 2026-07-10
updated: 2026-11-30
---

# DEV-021: 集成测试策略

集成测试回答的是“两个模块是否按同一份契约协作”，不是“每个模块内部函数是否返回正确值”。
因此它比单元测试更接近真实链路，也比 E2E 更可控、定位更快。

本册定三层判据：每层该证明什么、测试写在哪、失败时留什么证据。
单元与 Mock 见 DEV-022，浏览器全栈见 DEV-020。

## 1. 三层分工

| 层 | 范围 | 依赖 | 入口 |
|---|---|---|---|
| T1 | 单模块内部 | 纯 mock | 各模块单测 |
| T2 | 跨模块接口契约 | 真实进程或受控 fake | `test:integration:t2` |
| T3 | 多模块真实通信 | Docker 部分栈（冻结） | 按需 |

T1 与 T2 是日常路径：改动落在哪一层，就在哪一层补测试。

T3 的 Docker 后端处于冻结状态，真实栈验收走 host lane（DEV-020）；运行入口见 §5。

## 2. 各层判据

### 2.1 T1

T1 只验证本模块逻辑，不跨模块断言；外部依赖全部 mock，且 mock 形状必须与契约一致。
mock 绿不能当作集成完成的证据，它只说明本模块在该替身下行为正确。

### 2.2 T2

T2 至少有一条真实进程链路：HTTP、SSE 或数据库。
断言要落在 body、Content-Type、端点路径与状态码上；只断言状态码会把契约漂移放过去。

契约以 OpenAPI 为准，mock URL 必须与其中的路径一致。

失败时保留请求与响应摘要，不打印凭据或正文。

### 2.3 T3

T3 只在需要验证真实容器或跨服务传输时使用，且必须声明环境前提与清理步骤。
它成本高、定位慢，不能用它替代 T2。

## 3. 目录

| 模块 | T2 位置 |
|---|---|
| UI | `packages/ui/e2e/`、`src/**/__tests__/`（跨层用例） |
| CP | `packages/control-plane/src/test/java/.../integration/` |
| Agent | `packages/agent/tests/integration/` |
| Runtime | `packages/runtime/tests/` 下 integration 后缀的文件 |

目录只表达层级，不表达业务模块；业务分组用文件名前缀。

## 4. 契约清单

跨模块接口按类别维护，不在本文逐条抄字段：

| 类别 | 契约源 |
|---|---|
| HTTP 公开面 | `spec/protocol/http/openapi.yaml` |
| 服务间面 | `spec/protocol/http/openapi.yaml` 的 internal 段 |
| SSE 事件 | `spec/protocol/event-stream.md`（生命周期与 ownership）+ OpenAPI |
| MCP | `spec/protocol/mcp.md` |
| Session | `spec/session/` |
| 配置 | `config-schemas/*.json` |

新增或改契约必须同批改调用方与测试；只改一侧视为未完成。

## 5. 运行

```powershell
mise run test:integration
mise run test:cp
mise run test:agent
```

- `test:integration` 同时带起 t2 与 t3；只要 T2 时用 `mise run test:integration:t2`。
- CP 默认 H2；JSONB 相关实体用 Testcontainers PG。
- Agent 默认排除 integration，需要时显式开：`uv run pytest -m integration`。
- T3 需要 Docker，默认不跑；只在确需验证真实容器时显式启用。

## 6. 证据

集成测试失败要留下四项证据：

- 请求与响应摘要（脱敏）。
- 服务日志片段。
- 使用的 commit 与环境。
- 是否属于预存失败。

不区分预存失败与回归，测试债就会混进交付结论。
