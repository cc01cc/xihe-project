---
title: 羲和文档索引
category: dev-guide
lang: zh-Hans
skip_doc_render: true
sidebar_order: 0
---

# 羲和文档

通用 Agent 工具平台。编号按主题分块：00x 基础 / 01x 模块 / 02x 测试 / 03x 规范（见 DEV-030）。

## 开发指南

### 基础

- [DEV-028: 羲和项目概览（文档站入口）](DEV-028-project-overview.md)
- [DEV-001: 系统架构](DEV-001-system-architecture.md)
- [DEV-002: 开发者指南](DEV-002-developer-guide.md)
- [DEV-003: 配置管理](DEV-003-config-management.md)
- [DEV-004: 日志](DEV-004-logging.md)

### 模块

- [DEV-010: UI 架构](DEV-010-ui-architecture.md)
- [DEV-011: UI 检查清单](DEV-011-ui-checklist.md)
- [DEV-012: UI/UX 参考](DEV-012-ui-ux-references.md)
- [DEV-041: UI 工程门（文件长度、lint 豁免、spec 类型）](DEV-041-ui-engineering-gates.md)
- [DEV-042: UI 实现约定与陷阱](DEV-042-ui-implementation-notes.md)
- [DEV-013: Agent 架构](DEV-013-agent-architecture.md)
- [DEV-014: CP 架构](DEV-014-control-plane-architecture.md)
- [DEV-015: Runtime 架构](DEV-015-runtime-architecture.md)
- [DEV-016: MCP 架构](DEV-016-mcp-architecture.md)
- [DEV-017: Session 架构](DEV-017-session-architecture.md)
- [DEV-018: Known Issues](DEV-018-known-issues.md)
- [DEV-019: 数据库设计](DEV-019-database-schema.md)
- [DEV-024: 模块认证与密钥矩阵](DEV-024-authentication-matrix.md)

### 测试

- [DEV-020: E2E 测试策略](DEV-020-e2e-test-strategy.md)
- [DEV-021: 集成测试策略](DEV-021-integration-test-strategy.md)
- [DEV-022: 单元测试策略](DEV-022-unit-test-strategy.md)
- [DEV-023: 测试 Mock 策略](DEV-023-test-mock-strategy.md)
- [DEV-025: Agent 评测套件与 LLM 测试确定性](DEV-025-agent-evaluation.md)

### 规范

- [DEV-030: 文档规范与归属制](DEV-030-documentation-layout-and-frontmatter.md)
- [DEV-031: 沙盒后端契约](DEV-031-sandbox-backend-contract.md)
- [DEV-032: 术语规范（一词多义与多词一义）](DEV-032-terminology.md)
- [DEV-033: 新手首跑（gold path）](DEV-033-first-run-gold-path.md)
- [DEV-034: 四类规范契约地图](DEV-034-spec-contract-map.md)
- [DEV-035: API 设计标准](DEV-035-api-design.md)
- [DEV-036: 在 DSH 上跑 XH Lead 工作流](DEV-036-lead-workflow-on-dsh.md)
- [DEV-037: 授权模型（交集授权）](DEV-037-authorization-model.md)
- [DEV-038: 授权词汇类型学](DEV-038-authorization-vocabulary.md)
- [DEV-039: 主体级编排（run 不是图节点）](DEV-039-principal-orchestration.md)
- [DEV-040: Agent 身份（主体模型、凭据链、缺口清单）](DEV-040-agent-identity.md)

### 英文册（缺口与约定）

英文册 [`en/`](../en/INDEX.md) 只收录已翻译篇目；其余文档**保留中文原册**：
英文页需要时链接到中文文件并标 `(zh)`，不维护过期英文残稿（约定见 DEV-033、DEV-034）。
缺口普查、逐篇决定与翻译 backlog 记在
[PLAN-0763 证据](../../../../plans/PLAN-0763-XH-api-contract-docs/evidence/en-docs-gap.md)。

## 项目级 SPEC（Agent/GitHub-only）

- `spec/README.md`：XH 项目级契约入口（仓库根目录，不进入文档站）
- `spec/writing-guide.md`：中文 SPEC 写作、profile、Mermaid/ASCII 和验证规则

## PLAN-0328 / 合同入口

- [API OpenAPI](../../api/openapi.yaml) 与 [API inventory](../../api/inventory.md) 是当前公共/内部路由和 JSON 字段的 canonical contract。
- PLAN-0328 的审批、checkpoint、revert 证据见 [M3 证据](../../../../plans/archive/20260918/PLAN-0328-XH-change-safety-net/evidence/m3-revert-and-ui-2026-09-16.md)；本索引不复制设计细节。
- DEV-031 沙盒后端契约、DEV-032 术语规范见「规范」小节；PLAN 叙述用词以 DEV-032 为准。

## 用户手册

- [USER-001: 用户指南](USER-001-user-guide.md)

## 开发博客（叙事）

- [blog/](blog/README.md)：为什么这么设计、踩了什么坑（日期命名，不占 DEV 编号）
