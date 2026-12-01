# Package: xihe-runtime

文件系统、沙盒与进程管理 — Rust 服务。基于 rmcp + Axum + Tokio + bollard。

## Tech Stack

- **Rust**（edition 2024；工具链由 `rust-toolchain.toml` 固定，须与 `mise.toml` 的 rust 一致）
- **Cargo** — 构建与测试
- **rmcp** — MCP 服务器框架
- **Axum** — HTTP 服务器；**Tokio** — 异步运行时
- **bollard** — Docker API 客户端
- **rustix** — `openat2` FS 安全 helper（`fs` feature，仅 Linux 容器内）
- **cargo test + clippy** — 测试与 lint

版本以 `Cargo.toml` / `Cargo.lock` 为准，不在本文件抄数。

## Commands

### File-Scoped

- Unit test: `cargo test --locked --lib test_name`
- Lint single file: `cargo clippy --locked -- -W clippy::pedantic`
- 构建身份（不连栈）：`<cargo-target>/debug/xihe-runtime --print-build-commit` ⇒ `<sha12>[-dirty]` 或 `unknown`（见 DEV-015 §8）

### Full Suite

- `cargo build --locked` — 编译
- `cargo test --locked` — 全部测试（lib + integration）
- `cargo clippy --locked --all-targets -- -D warnings` — lint 门禁口径（`mise run lint:runtime` = fmt check + 本条）
- `cargo fmt` — 格式化；校验用 `cargo fmt --check`
- 工具链以 `rust-toolchain.toml` 为唯一来源，不在别处复述版本号

### Build output & target watermark

- **构建产物外置**：`A03-xihe/.cargo/config.toml` 把 target 指向`<one>/.tmp/cargo-target/main`（相对路径，**不写盘符**）；临时覆盖用 `CARGO_TARGET_DIR`，其优先级更高。
- 裸 `cargo build/check` 与 rust-analyzer 都走这条配置；**不要删除或提交该配置**，也不要再生成 `packages/runtime/target`。
- **冷 target 显著更慢**：首次构建要重编依赖，热态增量才快。改 runtime 前先确认 target 是热的，不要冷启。
- 改 runtime 构建或依赖后跑一次 `mise run check:runtime-target`；阈值与 force 条件以脚本输出为准，watch 级只打印。`mise run dev:host` 启动前会自动跑该检查。

## Project Structure

```text
src/
├── main.rs            # 入口（路由注册 + 配置轮询 + WorkspaceExecutionRouter）
├── lib.rs             # 库根
├── executor.rs        # WorkspaceExecutionRouter（per-request Docker exec 封装）
├── gateway.rs         # Runtime Gateway（per-workspace 分发）
├── fs.rs              # 文件系统操作（rustix openat2 helper）
├── sandbox.rs         # 沙盒实现（artifact store，BackgroundProcess frozen v1 schema）
├── workspace.rs       # 容器 + bridge 生命周期（Strict network-none + per-request exec）
├── container_runtime.rs # 容器内 runtime CLI（oneshot + /tmp/xihe-jobs；HTTP daemon 已退役）
├── inventory.rs       # 启动时 negative fallback 扫描
├── mxc_sdk.rs         # 进程内 mxc-sdk 一次性执行 + IsolationSession PTY adapter
├── terminal.rs        # 独立 terminal_* 工具面（PTY 生命周期 / 并发 admission）
├── job_engine/        # Windows 进程 Job 引擎（Job Object 归属 / 有界输出 / 取消与清理）
├── backend.rs         # SandboxBackend 接缝（ensure/destroy/execute/capabilities）
├── mcp_session.rs     # stdio MCP 会话（windows-host/mxc 宿主子进程；状态机 / 预算 / kill 回收）
├── remote_mcp.rs      # 远程 MCP 出网
├── ws_file_handler.rs # workspace 文件处理
├── workspace_events.rs # host notify watcher（有界队列 + 防抖；overflow → snapshot_required）
├── fetch.rs           # HTTP 出网
├── log_redact.rs      # 日志脱敏
└── error.rs           # 错误处理
```

上图只注释主链路文件；其余模块以 `src/` 实际内容为准，新增模块同批更新本表。

Runtime MCP session 的项目级 proposed 生命周期边界见 `../../spec/session/mcp-session.md`；当前实现以代码及 DEV-015 / DEV-016 为准。

## Key Conventions

- `snake_case` 命名（Rust 标准）。
- `packages/runtime/Cargo.lock` 是随部署二进制走的锁文件；Docker 构建一律 `cargo build --locked`。
- MCP endpoint 通过 rmcp 自动注册；配置文件通过 ConfigClient（HTTP）从 CP 获取。
- Sandbox backend、Workspace execution、Job、MCP transport 与 checkpoint 的实现细节见 DEV-015；backend 语义边界见 DEV-031。
- `apply_patch` 多文件写入失败时必须 best-effort rollback 已写文件。
- Checkpoint 使用 host-side shadow Git；不得读写用户仓库的 `.git/index` 或 branch。Workspace 不明、host Git 不可用或版本不适用时显式失败，不得静默回退。
- Linux container FS 写路径使用 `rustix::fs::openat2` 限制在 workspace 内并拒绝 symlink；内核不支持或路径校验失败时 fail-closed。其他 backend 的路径语义见 DEV-031。
- 不得自动从 Docker/MXC 失败回退到 host；Host execution 仅能作为明确选择的模式。
- 启动时只报告 Runtime 自身 liveness/readiness；按 workspace 获取 `WorkspaceExecutionSpec`，首次操作才 materialize Sandbox。
- Sandbox 执行实体的创建、重建或删除不得删除 WorkspaceStorage 文件。
- 仅 Strict profile 使用 `network_mode=none`；不得推广为所有 backend 共用的网络策略。Workspace 操作与 stdio MCP 不发布端口。
- Runtime 内部的进程 ID、policy 路径、MXC tier、secret 及宿主绝对路径不得透传到公共响应或 Agent/UI 契约。
- sandbox 容器资源默认值、env override、非法值回退和生效值记录见 DEV-003 §3；策略调整不得绕过配置校验。
- Handler 级 Fake 门：`main.rs` 内 `#[cfg(test)]` 模块直调 handler，stub CP（execution-spec）+ stub Fake MCP（127.0.0.1 随机端口，需
  `XIHE_REMOTE_MCP_ALLOW_INSECURE_LOCAL=true`），断言结果 + 注册表无容器 + `list_workspaces()` 为空；这是无 Docker 下最强的完成证据。

## Permissions

### Allowed

- 修改 `src/`、`tests/`、`Cargo.toml`

### Require Approval

- 新增外部 crate 依赖
- 沙盒安全策略变更

## Parent Project

详见 `../../AGENTS.md`。
