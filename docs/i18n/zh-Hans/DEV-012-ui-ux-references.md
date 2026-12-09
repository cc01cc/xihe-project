---
title: DEV-012 - UI/UX 参考项目
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 12
status: active
created: 2026-07-01
updated: 2026-12-03
doc_type: architecture
---

# DEV-012: UI/UX Reference Projects

这篇是设计参考索引，不是组件库清单。羲和使用 Vue 3、reka-ui（含 shadcn-vue 封装层）和 Tailwind v4，
因此只能借鉴其他产品的布局、交互模式、信息架构和视觉层级，不能直接搬 React/Vue 组件或整套样式系统。

参考项目不是 XH UI 的契约事实源。全局交互、设计系统与无障碍规则以 [`spec/ui/`](../../../spec/ui/)
和 DEV-010、DEV-011 为准；当参考产品的做法与契约冲突时，以契约为准。

通用标准与行业基线不在本文复制：WCAG 2.2、NN/g 十启发式、Apple HIG、Material 3、
IBM Carbon、Refactoring UI 的判据与阈值以根池 `ui-review` skill 的行业基线参考为唯一入口。

新增参考前先问两个问题：它对应哪个模块？它提供了哪一种我们还没有的能力？答不上来就不要加进清单。

## 通用 AI 聊天界面

| 项目 | 仓库/地址 | 借鉴范围 | xihe 对应模块 |
|------|----------|---------|-------------|
| **LibreChat** | `danny-avila/LibreChat` | 消息列表、模型选择器、Artifacts 渲染、会话管理、多用户权限 | `packages/ui/src/components/chat/` |
| **Lobe Chat** | `lobehub/lobe-chat` | 暗色/亮色主题一致性、消息气泡、模型选择 Popover、插件市场、PWA 布局 | `packages/ui/src/components/chat/` |
| **Open WebUI** | `open-webui/open-webui` | 3-tier 配置分层、Admin Panel、文档 RAG、pipeline 式模型管理 | `packages/ui/src/views/settings/ConfigSettings.vue` |
| **NextChat** | `ChatGPTNextWeb/NextChat` | 极简输入区、Preset/Mask、Artifact 弹窗、响应式侧边栏 | `packages/ui/src/components/chat/` |
| **pi-coding-agent** | `badlogic/pi-mono` / [pi.dev](https://pi.dev/) | 运行中 steering、完成后 follow-up、可分支 session tree；仅借鉴交互语义，不复制实现 | `packages/ui/src/components/chat/`（后置，见 BL-63） |

## Agent 编排与可视化

| 项目 | 仓库/地址 | 借鉴范围 | xihe 对应模块 |
|------|----------|---------|-------------|
| **Langflow** | `langflow-ai/langflow` | 节点式 Agent 流程编辑器、Playground 测试、执行 trace、MCP server 导出 | `packages/agent/`（未来可视化编排） |
| **Flowise** | `FlowiseAI/Flowise` | AgentFlow V2、Human-in-the-loop 节点、执行追踪、API/嵌入部署 | `packages/agent/`、`packages/ui/src/components/chat/ApprovalModal.vue` |
| **n8n** | `n8n-io/n8n` | 工作流节点编辑器、执行历史、权限控制、审计日志 | `packages/control-plane/`（未来工作流管理） |

## 代码 / 沙盒 / Workspace

| 项目 | 仓库/地址 | 借鉴范围 | xihe 对应模块 |
|------|----------|---------|-------------|
| **Bolt.new** | `stackblitz/bolt.new` | 聊天-文件树-预览三分栏、终端/浏览器集成、实时预览、Agent 执行状态 | `packages/ui/src/components/workspace/` |
| **Replit Agent** | `replit/replit-agent`（如开源） | 文件树、包管理、运行输出面板、计划/执行交互 | `packages/ui/src/components/workspace/` |
| **Cursor / Cline** | 商业/VS Code 扩展 | Agent Plan/Act 模式、工具调用审批、diff 可视化、checkpoint | `packages/ui/src/components/chat/ApprovalModal.vue`、`packages/ui/src/components/workspace/DiffViewer.vue` |

## 知识库 / RAG

| 项目 | 仓库/地址 | 借鉴范围 | xihe 对应模块 |
|------|----------|---------|-------------|
| **AnythingLLM** | `Mintplex-Labs/anything-llm` | Workspace 隔离、文档上传/embedding、引用来源、chunking 配置 | `packages/ui/src/views/resources/KnowledgeResourceView.vue`（现为缺口说明页） |
| **NexusRAG** | `LeDat98/NexusRAG` | Inline citation badge、source card、文档查看器跳转、Agent step timeline | `packages/ui/src/components/chat/parts/` + `MarkstreamCodeBlockAdapter` |
| **RAG Web UI** | `rag-web-ui/rag-web-ui` | 文档处理状态、引用展示、API key 管理 | `packages/ui/src/views/resources/KnowledgeResourceView.vue`（现为缺口说明页） |

## 管理后台 / 配置面板

| 项目 | 仓库/地址 | 借鉴范围 | xihe 对应模块 |
|------|----------|---------|-------------|
| **shadcn-admin-kit** | `marmelab/shadcn-admin-kit` | CRUD、数据表、RBAC 权限矩阵、侧边栏导航 | `packages/ui/src/views/settings/` |
| **shadcn/ui Dashboard** | `https://ui.shadcn.com/examples/dashboard` | 数据展示、卡片布局、表单、响应式 | `packages/ui/src/views/settings/` |

## shadcn-vue 官方新组件调研（2026-07/08，详见 PLAN-243 附录 A）

版本已最新（`^2.8.2`），无需升级。按落地状态分三档：

| 状态 | 组件 | 结论 |
|------|------|------|
| 已落地 | Typeset（排版节律）、审批剧本测试（替 `@shadcn/helpers`，其 peer 依赖 AI SDK 不兼容）、shimmer/scroll-fade（早已存在） | PLAN-243 M2 |
| 暂不用 | Questionnaire（无多步 intake 可承载；触发条件：规划澄清式追问时直接采用） | PLAN-243 M3 |
| 评估入库 | 聊天五件套：Attachment 换展示层首选、Marker 信息架构升级次选、Scroller 绝不动、Bubble 随缘 | PLAN-243 M4 |

注意：官方五件套与自研五族**同名**，文档中必须加“自研版/官方版”前缀区分。

## 限制说明

- **禁止直接复制组件代码**：上述项目多为 React/Ant Design，与 xihe 的 Vue + reka-ui 栈不兼容。
- **禁止引入其完整设计系统**：只提取适合 xihe 的交互模式，并在 xihe 的设计 token 下重新实现。
- **新增参考项目前需评估**：是否与 xihe 的模块职责匹配，是否会造成技术栈冲突。

## 标准与基线

通用判据不在本文重复：

- WCAG 2.2 AA、焦点/键盘/触控/读屏、状态播报 → 根池 `ui-review` 的无障碍参考。
- 六维、布局与断点、内容与 i18n、动效、业务/AI 状态 → `ui-review` 的对应参考。
- 引用标准时写「条目 + 阈值 + 换算后的 XH token 值」，来源在 `ui-review` 的行业基线参考查。

## 语言

- 参考产品文案不是 XH 文案；落地文案统一走 `zh-Hans` / `en`。
- 产品名、协议名和代码标识保留英文；不把 `zh-CN`/`en-US` 写进 UI 规范值。
- 语言切换后布局不得因英文长词撑破。

