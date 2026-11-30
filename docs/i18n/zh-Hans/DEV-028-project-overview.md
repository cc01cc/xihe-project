---
title: DEV-028 - 羲和项目概览
category: dev-guide
sidebar_order: 0
lang: zh-Hans
sidebar_group: "项目概览"
status: active
created: 2026-11-29
updated: 2026-11-29
doc_type: runbook
---

# DEV-028: 羲和项目概览

本页是**文档站入口**，只负责「这是什么 + 从哪里开始读」。
仓库级安装步骤、技术栈清单与功能状态表在
[README.zh-Hans.md](../../../README.zh-Hans.md)；
本页不复制 README 正文，避免两处同时漂移。

## 1. 羲和是什么

羲和（Xihe）是通用 Agent 多主体协作平台。
人与 Agent 都是团队里的角色，各有职责与权限边界，而不是「人用工具、工具执行」。

三个控制面各自负责一件事：

| 面 | 负责 |
| --- | --- |
| Control Plane | 认证、权限、审计、路由与 MCP 反向代理 |
| Agent | LLM 编排、工具选择、记忆与技能装配 |
| Runtime | 受限工作区里的进程与文件执行 |

主体与权限模型见 [DEV-037](DEV-037-authorization-model.md)、
[DEV-038](DEV-038-authorization-vocabulary.md)、[DEV-040](DEV-040-agent-identity.md)。

## 2. 当前状态

项目处于积极开发期：API 与数据结构会变，不可用于生产环境。
能力全景只有一张表，在 [README.zh-Hans.md §4](../../../README.zh-Hans.md)，
本页不复述状态图标。

最短可运行路径同样在 README §1；`mise run dev:host` 是唯一日常入口。

## 3. 按角色选读

- **第一次跑起来**：[DEV-002 开发者指南](DEV-002-developer-guide.md)、[DEV-033 新手首跑](DEV-033-first-run-gold-path.md)
- **看整体架构**：[DEV-001 系统架构](DEV-001-system-architecture.md)
- **改 UI 模块**：[DEV-010 UI 架构](DEV-010-ui-architecture.md)
- **改 Agent 模块**：[DEV-013 Agent 架构](DEV-013-agent-architecture.md)
- **改 Control Plane**：[DEV-014 CP 架构](DEV-014-control-plane-architecture.md)
- **改 Runtime**：[DEV-015 Runtime 架构](DEV-015-runtime-architecture.md)
- **写测试**：[DEV-020 E2E](DEV-020-e2e-test-strategy.md)、[DEV-021 集成](DEV-021-integration-test-strategy.md)、[DEV-022 单元](DEV-022-unit-test-strategy.md)
- **写文档或契约**：[DEV-030 文档规范](DEV-030-documentation-layout-and-frontmatter.md)、[DEV-034 契约地图](DEV-034-spec-contract-map.md)、[DEV-035 API 设计](DEV-035-api-design.md)
- **用产品**：[USER-001 用户指南](USER-001-user-guide.md)

术语以 [DEV-032](DEV-032-terminology.md) 为准：同一篇文档里一个词只表达一件事。

## 4. 仓库入口与本文档站的分工

| 入口 | 用途 |
| --- | --- |
| 仓库根 `README.zh-Hans.md` | 克隆后第一次跑、技术栈、功能状态 |
| 仓库根 `README.md` | 同一份内容的英文版 |
| 文档站本页 | 导航：按角色决定读哪一篇 |
| [INDEX.md](INDEX.md) | 全量编号清单（纯导航，不在站点渲染） |

两个根 README 都是实体文件，不使用 symlink，也不进入文档站扫描面；
规则见 [DEV-030 §1.1](DEV-030-documentation-layout-and-frontmatter.md)。

## 5. 许可

Apache-2.0。

## 参考阅读

- [DEV-001: 系统架构](DEV-001-system-architecture.md)
- [DEV-002: 开发者指南](DEV-002-developer-guide.md)
- [DEV-032: 术语规范](DEV-032-terminology.md)
- [DEV-034: 四类规范契约地图](DEV-034-spec-contract-map.md)

