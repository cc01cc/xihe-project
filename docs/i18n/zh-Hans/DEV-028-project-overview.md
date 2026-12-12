---
title: DEV-028 - 羲和项目概览
category: dev-guide
sidebar_order: 0
lang: zh-Hans
sidebar_group: "项目概览"
status: active
created: 2026-11-29
updated: 2026-12-13
doc_type: runbook
---

# DEV-028: 羲和项目概览

本页是文档站入口，只回答两件事：羲和是什么，进来先读哪篇。
安装步骤、技术栈与功能状态表在 [README.zh-Hans.md](../../../README.zh-Hans.md)，本页不复制。

## 1. 羲和是什么

羲和（Xihe）是通用 Agent 多主体协作平台：人与 Agent 都是团队里的角色，
各有职责与权限边界，而不是「人用工具、工具执行」。
语言无关契约在 `spec/`，满足契约的实现都能装配到对应模块位。

三个控制面各自负责一件事：

| 控制面 | 负责 |
|---|---|
| Control Plane | 认证、权限、审计、路由与 MCP 反向代理 |
| Agent | LLM 编排、工具选择、记忆与技能装配 |
| Runtime | 受限工作区里的进程与文件执行 |

## 2. 当前状态

积极开发期：API 与数据结构会变，不可用于生产环境。
能力全景与最短可运行路径在 README（§1、§4）；日常入口只有 `mise run dev`。
状态只有四态：可用 / 有限制 / 进行中 / 冻结，逐项边界在领域文档维护，本页不复述。
模块边界与协议见 [DEV-001](DEV-001-system-architecture.md)，
已知问题与技术债见 [DEV-018](DEV-018-known-issues.md)。

## 3. 按角色选读

- 先跑起来：[DEV-002 开发指南](DEV-002-developer-guide.md)
- 看整体架构：[DEV-001](DEV-001-system-architecture.md)
- 改 UI：[DEV-010 UI 架构](DEV-010-ui-architecture.md)
- 改数据模型：[DEV-019 数据库设计与迁移](DEV-019-database-schema.md)
- 沙盒与执行：[DEV-031 沙盒后端契约](DEV-031-sandbox-backend-contract.md)
- 配置边界：[DEV-003 配置管理](DEV-003-config-management.md)
- 身份与授权：[DEV-024](DEV-024-authentication-matrix.md)
- 写测试：[DEV-020 E2E 测试策略](DEV-020-e2e-test-strategy.md)
- 写文档：[DEV-030 文档规范](DEV-030-documentation-layout-and-frontmatter.md)
- 用产品：[USER-001 用户指南](USER-001-user-guide.md)

## 4. 仓库入口与文档站的分工

| 入口 | 用途 |
|---|---|
| 仓库根 README.zh-Hans.md | 克隆后第一次跑、技术栈、功能状态 |
| 仓库根 README.md | 同一份内容的英文版 |
| 文档站本页 | 按角色决定读哪一篇 |
| [INDEX.md](INDEX.md) | 全量编号清单（纯导航，不进站渲染） |

两个根 README 都是实体文件，不用 symlink，也不进文档站扫描面（DEV-030 §1.1）。

## 5. 许可

Apache-2.0。