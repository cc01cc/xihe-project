# xihe — 通用 Agent 运行时平台

四模块 Hub-Module：多 Agent 编排、工具调用、沙盒执行、权限控制。

## 读法与路由

- 本文件只放**跨模块硬规则与顶层路由**，单包细则一律下沉至对应子目录 `AGENTS.md` 与 `DEV-xxx`。
- 冷启动顺序：本文 → 对应子目录 `AGENTS.md`（`packages/{ui,control-plane,agent,runtime}/AGENTS.md`、`spec/AGENTS.md`、`docs/AGENTS.md`）。
- `DEV-xxx` 正文在 `docs/i18n/zh-Hans/`（双语 `docs/i18n/en/`）；`spec/` 是目标契约，不等于已实现；`DEV-018` 是 Known Issues 与技术债入口。

| 模块 / 目录 | 职责 | 语言 / 栈 | 局部指南 |
| --- | --- | --- | --- |
| `packages/ui/` | 前端 | Vue 3 / Vite / TypeScript | `packages/ui/AGENTS.md` |
| `packages/control-plane/` | 路由 + 认证 + MCP 反代 | Java / Spring Boot | `packages/control-plane/AGENTS.md` |
| `packages/agent/` | LLM 编排 + 工具调用 + RAG | Python / LangChain | `packages/agent/AGENTS.md` |
| `packages/runtime/` | 文件系统 + 沙盒 + 进程管理 | Rust / rmcp | `packages/runtime/AGENTS.md` |
| `packages/xihe-cli/` | CLI + host E2E 入口（`packages/xihe-cli/host.mts`） | TypeScript | `packages/xihe-cli/` 无独立 AGENTS.md，规则见本文 |
| `scripts/` | 本机编排 + 门实现（`mise.toml` 是任务唯一入口） | TypeScript / PowerShell | `scripts/AGENTS.md` |

- 精确版本以各包 manifest 与 toolchain 为准（不在此手写小版本号）；架构边界见 `DEV-001`（系统架构）与 `DEV-031`（沙盒后端）。

## 高频命令与运行红线

- 安装/前置 → `DEV-002 §2`（`mise install` / `mise run setup`）；重置/清理见 `DEV-002 §4`（`mise run clean` 永久删除）。
- 日常起服务用 `mise run dev`，脱机常驻才用 `dev:stack`；不直调 `stack-run.mjs` 期望服务常驻（租约见 `DEV-002 §3–§4.10`）。
- **docker 冻结**：默认 `direct_attach`；`managed_import` 与 docker 工作区均 fail-closed；禁启 `dev:full`、`dev:backend`、Compose E2E 与 `image:workspace:build`。
- 收尾跑 `mise run validate`（契约面必过 `check:openapi`）；门清单与档位以 `mise.toml` 的 `[tasks.*]` 为唯一真源（`mise tasks` 现查），端口事实源见 `scripts/lib/stack-ports.mts`。

## 跨模块硬规则

- **跨协议同批同步**：涉及 route/SSE/AgentEvent/durable record/OpenAPI/Flyway/env/tool-surface/Spec Impact 的改动，
  先定契约并同批同步 OpenAPI、消费者、受影响 DEV 与测试，验真实链路（OpenAPI 流程见 `spec/AGENTS.md`）。
- **配置边界（`DEV-003`）**：bootstrap/deploy env 与 ConfigService 业务配置不同层；配置 key 变更同批同步 schema、导入模板、
  UI 表单与 store 域白名单；新增 `XIHE_*` 变量须登记；env/DB 冲突显式呈现不静默。
- **日志与 secret**：禁记录原始 token/凭证/私钥/不可信正文（保留脱敏；**没有**自动 secret 扫描门，落盘面靠 `logs/` 不入库 + 写侧脱敏 + 评审，`DEV-002/004`）；`.env*` 入库只放非敏感占位，真实凭证由本机或部署注入（`DEV-002/003/024`）。
- **代码与安全底线**：术语见 `DEV-030`；`catch` 必须记录、转换或重抛（`exception-audit`）；Service 层保留纯函数边界；MCP 逻辑入口无协议会话（入站 403 `MCP_SESSION_INVALID`，`DEV-001/024`）。
- **验证分级与测试**：L0 默认受影响子集，L1 里程碑，L2 全量三触发点（卡面判据全绿 / 跨层契约合并前 / 发布或归档前）；
  编译/类型/lint 永不冻结；UI/浏览器消费者必跑真实 Playwright，Mock/Compose/Host 串行防 OOM（`DEV-002/020`）。
- **证据按批次/版本留一次**：同批次多笔 commit 共用一次取证（受影响门 + 收口时一次 `validate`），不逐 commit 重跑。
  纯文档/任务卡/调研报告不进门禁，给结论、`文件:行` 与「未证实清单」即可。
  门或基线**自身**被改时仍必须单独跑该门与其 `--selftest`。
- **开发期无兼容包袱**：MVP 前直接清库重建，不引入别名、双活、deprecated 或迁移存量；确需兼容层先停手评审。

## 项目 Skills

按需读 `.agents/skills/<name>/SKILL.md`：

- `ai-chat-ui-design`：AI 聊天界面设计（MessageScroller 流式/自动滚动）
- `dev-host-verification`：host readiness / M1 / E2E profile 与可恢复清理
- `xc-cross-cutting-checklist`：XH 跨协议/跨服务变更 checklist（API/SSE/AgentEvent/OpenAPI/Flyway/UI 三层同步）
- `xh-settings-ui-design`：设置区 UI 判据（层×域两层模型 / 内容列 1152px / 计数与徽标量纲 / 字段级编辑闭环 / vendor 优先）

## 权限与提交

- **Allowed**：按当前任务范围改本项目文档、源码与配置；本仓默认单 checkout（`develop`），不新建 worktree；本地 commit 遵循仓库 Git 规则。
- **Require Approval**：架构级变更（新增模块或通信协议）、破坏式 API、生产部署、发布、推送与版本 bump。
- **提交规范**：首行 `<type>(<scope>): <摘要>`，正文只写必要背景；提交前跑受影响门与测试，全量门留任务验收。
