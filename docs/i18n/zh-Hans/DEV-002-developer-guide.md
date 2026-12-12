---
title: DEV-002 - 开发者指南
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 2
status: active
created: 2026-05-28
updated: 2026-12-11
doc_type: runbook
---

# DEV-002: 开发者指南

本文只保留拿到仓库后的安装、首启与环境准备。
运行方式、调试、测试与构建见 §3 的专题册；配置字段的含义见 DEV-003，日志见 DEV-004。

## 1. 仓库结构

羲和的核心系统由四类模块组成，模块之间只通过 Control Plane（下称 CP）通信。
下图展示当前参考装配；模块边界以 `spec/` 契约为准，不以目录或语言划分。

Go 与 MoonBit 的 control-plane 目录是 CP 的替代实现研究轨，不是额外业务模块：

```text
xihe/
├── packages/
│   ├── ui/                    # Vue 3 + Vite + Tailwind + reka-ui
│   ├── control-plane/         # CP 参考实现：Java + Spring Boot + Maven
│   ├── control-plane-go/      # Go CP 研究轨（HTTP/auth/event/trigger 部分实现）
│   ├── control-plane-moonbit/ # MoonBit CP 研究轨（HTTP/JWT/conformance 部分实现）
│   ├── agent/                 # Python 3.12 + LangChain/LangGraph + uv
│   └── runtime/               # Rust 1.97.1 edition 2024 + cargo
├── docs/i18n/{zh-Hans,en}/    # 公开文档；编号规则见 DEV-030
├── scripts/                   # dev-host、reset-admin、扫描与门脚本
├── docker/images/workspace/   # workspace 容器镜像
├── mise.toml                  # 工具链与跨模块任务
└── docker-compose.yml         # 只用于 PostgreSQL
```

UI 依赖在 `packages/ui/` 内由 pnpm 管理；根 `pnpm-workspace.yaml` 只约束包范围与构建白名单。
所有跨模块任务统一从 `mise run` 进入，不手工拼一长串模块命令。

## 2. 安装与首次准备

先安装固定工具链，再执行仓库初始化：

```powershell
mise install
mise run setup
```

`.env`、`.env.dev`、`.env.test`、`.env.prod` 都已入库，只放非敏感占位值。
本机覆盖写 `.env.local`，它已被 git 忽略。

工具链版本以 `mise.toml` 为准。
Docker 只用于 PostgreSQL；WSL2 只作为 Docker 后端，不承担开发命令。

这个仓库可以单独 clone，不依赖上层工作区。

端口默认值的事实源是本仓 `packages/xhkit/src/lib/stack-ports.mts`；上层工作区的 `scripts/ports.mjs` 只是镜像，改一侧必须同批改另一侧。

Checkpoint 存储默认使用 `git`。
`self` 只允许在 dev 或 staging 环境使用，并且必须显式设置 `XIHE_CHECKPOINT_SELF_ACK=1`。

日常安装优先用 `mise run setup`，避免漏掉共享步骤。
只想安装单个模块依赖时，按模块执行：

| 模块 | 命令 |
|---|---|
| UI | `cd packages/ui; pnpm install` |
| Agent | `cd packages/agent; uv sync --all-extras` |
| CP | `cd packages/control-plane; mvn dependency:resolve` |
| Runtime | `cd packages/runtime; cargo fetch` |

### 2.1 首次启动时是否自动建管理员

默认不建管理员，由配置项 `cp.bootstrap.seed-admin=${XIHE_SEED_ADMIN:false}` 控制。

空库启动后，`/api/v1/auth/bootstrap-status` 返回 `{"initialized":false}`，UI 进入 `/onboarding`，由第一个注册账号承担管理员职责。

开发、测试与演示环境通常希望直接有可登录账号，此时显式打开种子开关：

```powershell
$env:XIHE_SEED_ADMIN = 'true'
$env:XIHE_DEV_ADMIN_PASSWORD = '<足够强的密码>'
mise run dev
```

种子逻辑有两处幂等：

- 邮箱已存在时复用原账号。
- 已有密码保持原值，不被覆盖。

补建管理员后撤掉开关并重启一次，避免以后每次启动都重新执行种子。

`reset-admin` 只执行 UPDATE，目标账号不存在时退出码为 3，不能替代首次建号。

`mise run dev` 车道在操作者未显式设置 `XIHE_SEED_ADMIN` 时会补成 `true`；要模拟全新安装，必须显式设成 `false`。

### 2.2 模型默认与配置管理

DeepSeek 的离线默认与首装 catalog 默认统一为 `deepseek-flash`。
显式配置 profile 时使用同一个模型 id：

```bash
curl -X PUT http://localhost:8080/config/admin/llm-provider \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"profile": {"providerId": "deepseek", "connectionKey": "default", "model": "deepseek-flash"}}'
```

配置字段与作用域见 DEV-003。

## 3. 运行、调试、测试与交付

运行、调试、测试、构建与版本各有一册专题；本页只保留安装、首启与索引。

| 册 | 覆盖 |
|---|---|
| [DEV-043 运行方式](DEV-043-runtime-modes.md) | 日常开发全栈、单 CP 调试、多栈并行与打包产物 |
| [DEV-044 全栈调试](DEV-044-fullstack-debugging.md) | 日志、最短真实链路、verify 与 dev-stack 租约 |
| [DEV-045 测试入口](DEV-045-test-entry-points.md) | 单元、集成与 E2E 的命令与边界 |
| [DEV-046 构建与版本](DEV-046-build-version-and-worktree.md) | Rust 构建缓存、版本 bump、提交、worktree 与开发期数据 |
