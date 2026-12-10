---
title: DEV-046 - 构建缓存、版本与 worktree
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 46
status: active
created: 2026-12-11
updated: 2026-12-11
family: DEV-002
doc_type: runbook
---

# DEV-046: 构建缓存、版本与 worktree

本文是 [DEV-002](DEV-002-developer-guide.md) 拆出的构建与交付册，覆盖 Rust 构建
缓存、模块独立版本、提交信息、worktree 池与开发期数据。
运行方式见 [DEV-043](DEV-043-runtime-modes.md)，测试入口见
[DEV-045](DEV-045-test-entry-points.md)。

## 1. Rust 构建缓存

构建产物位置由 `XH_CARGO_TARGET_ROOT` 决定，本机值写 gitignored 的
`mise.local.toml`，不把机器路径入库。
布局是 `<root>/{main,stack-N,e2e}`；linked worktree 再加一层
`<root>/<worktree-dir>/`，避免两个 lane 在同一 stack id 上互相覆盖 exe。

优先级：

1. `CARGO_TARGET_DIR`
2. `XH_CARGO_TARGET_ROOT`
3. 工作区 `.tmp` 下的旧推导

变量都没设时保持旧行为。
相对路径或不存在根目录会 fail-fast，不会悄悄在旧盘构建。
在 shell 里 export 不能压过 `mise` 自己的环境；改 `mise.local.toml` 或重跑环境脚本。

`.cargo/config.toml` 是生成物，不入库。
`scripts/worktree-env.ps1` 按解析出的根写入 `target-dir`：
主 checkout 是 `<root>/main`，linked worktree 是
`<root>/<worktree-dir>/main`。
生成值必须与 wrapper 解析值逐字节一致，否则裸 `cargo` 与 wrapper 会落到两个 target。

```powershell
cd packages/runtime
cargo metadata --format-version 1 --no-deps |
  node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>console.log(JSON.parse(s).target_directory))"
```

mise 的 cargo 任务统一走 `scripts/cargo-run.mjs`。
wrapper 继承 stdio，原样透传退出码，并且只在设置了 `XH_CARGO_TARGET_ROOT` 且未设
`CARGO_TARGET_DIR` 时注入 target。
`cargo fetch` 保持裸调用，因为它写 `CARGO_HOME`，不写 target。

每个 worktree 使用自己的 target。
多个 worktree 共用一个 target 会在 target lock 上串行；Windows 上运行中的服务还会
占用 exe，导致另一个构建失败。

`mise run clean:runtime-sweep` 只作用于当前 `cargo metadata` 解析出的单个 target，
不扫描其它项目。
大小阈值与单位以脚本自身的 help/config 为准，不在文档抄固定数字。
`mise run clean` 是永久删除入口，不进回收站；执行前先停服务和构建。

## 2. 模块独立版本

四个核心模块独立版本，权威来源只有各自 manifest；业务代码不出现版本字面量。
Go/MoonBit 研究实现使用各自 manifest，不进入主线 release version。

| 模块 | 权威来源 | 派生方式 |
|---|---|---|
| UI | `packages/ui/package.json` `version` | Vite `define` → `VITE_XIHE_SERVICE_VERSION` |
| CP | `packages/control-plane/pom.xml` `<version>` | Maven filter `pom.properties` → `GET /api/v1/version` 与 MCP `clientInfo` |
| Agent | `packages/agent/pyproject.toml` `version` | `importlib.metadata.version("xihe-agent")` → health 与 `/version` |
| Runtime | `packages/runtime/Cargo.toml` `version` | `env!("CARGO_PKG_VERSION")` → `/ready` 与 `/version` |

### Bump 清单

1. 选模块与 semver：0.x 下 breaking 或 feature 走 minor，修复与内部改动走 patch。
2. 只改该模块 manifest 的 version。
   不要手改 `uv.lock`、`Cargo.lock` 或 `pnpm-lock.yaml` 里的模块条目。
3. 需要时让工具刷新锁：`uv lock`、`cargo check`（或
   `cargo update -p xihe-runtime`）、`pnpm install --lockfile-only`。
4. 在根 `CHANGELOG.md` 的 `[Unreleased]` 增条目；发布时移到版本标题下。
5. 跑 `node packages/xhkit/src/gates/check-versions.mts`。
6. 重启该模块，核对 Agent health、Runtime `/ready`、`GET /api/v1/version` 与
   Settings → Monitoring 一致。
7. 同批更新受影响的文档引用；不要把会漂的版本号抄进 README。

### 部署身份

`GET /api/v1/version` 返回：

- `stackId`：`XIHE_STACK_ID`，默认 `stack-1`；这是唯一允许读取它的模块面。
- `releaseChannel`：`XIHE_RELEASE_CHANNEL`（`stable|beta|dev`，默认 `dev`）。
- `startedAt`：CP 进程启动时间。
- `commit` 与 `modules.*.commit`：`XIHE_BUILD_COMMIT`；未注入时为 `null`。
- `modules.cp/agent/runtime`：模块版本；Agent 或 Runtime 不可达时该模块为 `null`，
  端点仍返回 200。
- 不含 `modules.ui`：UI 显示自己的 `VITE_XIHE_SERVICE_VERSION`。

已知限制：IDE 直接运行且不委托 Maven 做 resource filtering 时，`pom.properties`
可能仍是 `@project.version@`。
`BuildVersion` 会拒绝并返回 `null`，同时打 WARN；用 `mvn spring-boot:run` 或 Maven
构建才能得到真实版本。
commit 从不伪造；没有构建或部署注入时，UI 显示"未注入"。

## 3. 提交信息、worktree 与开发期数据

### 提交信息

首行是 `<type>(<scope>): <summary>`；不带 emoji，不以句号结尾，也不要以
“更新”“修改”“调整”“优化”“处理”“完善”“整理”开头。
直接说改了什么，body 放在空行之后。

建议 body 段名：`Why:`、`What:`、`Verify:`、`Risk:`。
只写为什么与怎么验，不重复 diff。

合并分支前先校验分支自身历史：

```powershell
node packages/xhkit/src/gates/check-commit-msg.mts --range develop..<branch> --enforce
```

门只读 `develop` 上的历史；分支内超宽或未引用 commit 会在合并后才暴露。
白名单只接受已进 `develop`、不可改写的既成事实，每条必须带 reason，禁止批量回填。

### worktree 池

A03 的隔离实施复用固定池槽位。
“常驻模块分支槽”与“任务槽”的先后顺序由 `worktree-lifecycle` skill 所有。
只有池内全忙且用户明确授权时才新建，并且必须同批登记池表
`.local/xh-d28/worktree-pool.md`。
不要用 Kilo 或 Agent Manager 的 worktree 模式替代，那是另一套机制。

### 开发期数据

XH 尚未上线，本地和隔离栈的开发数据可以丢弃。
schema 变更可以直接清库重建；不写回填脚本，不做双读双写，不加灰度开关，也不保留
新旧快照兼容分支。
行数对比不是验收判据。

这条规则只适用于开发期数据。
发布产物、备份、`.local/evidence/` 与仓库历史不在此列。
清库前必须声明目标栈与库身份，避免误清他人 lane。
