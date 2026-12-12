---
title: DEV-015 - Runtime 架构
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 15
status: active
created: 2026-08-20
updated: 2026-11-30
doc_type: architecture
---

# DEV-015: Runtime 架构

> 定位：Runtime 的职责、沙箱后端、文件与 Job 契约。
> CP 如何调用 Runtime 见 DEV-014；沙箱后端冻结与解冻见 DEV-031。

## 1. 职责

Runtime 是 Rust 1.97.1 服务，负责 workspace 的执行面。
它把“Agent 想操作文件或命令”变成宿主上的真实副作用：

- 懒物化 workspace；
- 执行文件读写与目录浏览；
- 起停后台 Job；
- 提供 checkpoint 影子 Git；
- 上报 workspace 文件事件。

Runtime 不持有 Provider 凭据，也不调用模型。
它不判断模型该怎么回答，只在明确授权后执行。

## 2. 接口边界

| 面 | 入口 | 调用者 |
|---|---|---|
| 文件 | `/api/v1/workspaces/{id}/files` | CP 反代 UI |
| 环境 | `/api/v1/workspaces/{id}/environment` | CP 代理 |
| Job | `/api/v1/workspaces/{id}/jobs` | CP 代理 |
| 事件 | `/internal/v1/runtime/workspaces/{id}/events` | Runtime → CP |
| 能力 | `/internal/v1/runtime/{jobs,checkpoints}/capabilities` | CP 探测 |

`/health` 是 liveness，`/ready` 是 readiness。

workspace 首次操作时才懒物化，不在 ready 阶段全量建。
否则启动成本会随 workspace 数量线性增长。

## 3. 沙箱后端

| 后端 | 状态 | 用途 |
|---|---|---|
| `windows-host` | 可用 | 直接跑宿主进程 |
| `windows-mxc` | 可用 | MXC 隔离进程 |
| `docker` | 冻结 | 产品面、测试面、默认值一起冻 |

后端能力由 Runtime 探测，CP 只透传 `available/unavailableReason`。
CP 不维护“哪些执行模式有启动器”的常量表，避免两处各写一份能力清单。

### 3.1 能力探测

`GET /environment` 的 `jobCapability` 由 CP 每次请求组装：

- 200：直传。
- 501：`available=false + CONTAINER_JOBS_SERVED_BY_DOCKER`。
- 不可达：`available=false + RUNTIME_UNREACHABLE`。

能力探测失败只降级本块，不阻断 environment 其余字段。
Runtime 的一项能力缺失，不会让整个环境页面变成不可用。

## 4. 文件与工作区

文件操作的边界是“先确认路径确实属于当前 workspace，再执行”：

- **路径**：按 workspace 作用域校验，拒绝路径逃逸、符号链接穿越与绝对路径注入。
- **配额**：上传单文件上限 64 MiB；附件上传由 CP 管，单文件 500 MiB。
- **事件载荷**：只带相对路径、类型、来源、sequence，不带正文。
- **gap 恢复**：事件 gap 时发 `snapshot_required`，UI 走 HTTP/MCP 重建。

## 5. Job

Job 是 Runtime 起的后台进程，CP 侧 canonical 身份是 domain `jobId`。
Runtime 的进程句柄只用于执行，不替代 CP 的 durable 状态。

| 阶段 | 说明 |
|---|---|
| start | CP 先建 durable 行，再派发；幂等由 CP 唯一索引负责 |
| running | 状态前进写 history；Runtime 回报 |
| cancel | 四阶段终止；未确认返回 502 |
| settle | 终态一次性；不可回退 |

Runtime bootId 变化时，CP 把跨重启 Job 落 `interrupted`，不自动重放。
这样同一个副作用不会被执行两次。

Job output 分页按字节，UTF-8 rune 边界由 Runtime 保证。

## 6. Checkpoint

Checkpoint 的事实分两层：Runtime 负责影子 Git，CP 保存切片记录。

- capture 结果带 `sliceRef`、`changedFiles`、`state`；嵌套仓另带 `nestedRepos[]`。
- 嵌套仓发现读面有 30 秒 TTL；声明、修改或删除根时立即 evict。
- execute-revert 有三道 409 门：脏仓、未确认、跨根旧切片（`CROSS_ROOT_LEGACY_SLICE`）。

## 7. 已知边界

- Windows host 通道无 sandbox、无 policy 门。
- docker 后端冻结期间，既有 docker workspace 的写面返回 503。
- Runtime 无 per-request trace；文件读取失败在 Runtime 侧零日志。
- docker 模式下 Runtime 感知不到容器内在飞 Job；CP durable 门仍是主防线。
