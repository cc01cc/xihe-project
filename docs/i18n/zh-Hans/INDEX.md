---
title: 羲和文档索引
category: dev-guide
lang: zh-Hans
skip_doc_render: true
sidebar_order: 0
updated: 2026-12-13
---

# 羲和文档

通用 Agent 多主体协作平台。编号是稳定身份；分类与写作规则见 DEV-030。

## 项目概览

- [DEV-028: 羲和项目概览（文档站入口）](DEV-028-project-overview.md)
- [DEV-001: 系统架构](DEV-001-system-architecture.md)

## 开发指南

- [DEV-002: 开发者指南（首跑、运行、调试、构建）](DEV-002-developer-guide.md)
- [DEV-003: 配置管理](DEV-003-config-management.md)
- [DEV-010: UI 架构与实现规范](DEV-010-ui-architecture.md)
- [DEV-019: 数据库设计与迁移](DEV-019-database-schema.md)
- [DEV-020: 测试策略与入口](DEV-020-e2e-test-strategy.md)
- [DEV-024: 身份、认证与授权](DEV-024-authentication-matrix.md)
- [DEV-031: 沙盒后端契约](DEV-031-sandbox-backend-contract.md)
- [DEV-018: 当前已知问题](DEV-018-known-issues.md)

## 规范

- [DEV-030: 文档规范、术语与契约地图](DEV-030-documentation-layout-and-frontmatter.md)

## 用户手册

- [USER-001: 用户指南](USER-001-user-guide.md)

## 项目级 SPEC

- [`spec/README.md`](../../../spec/README.md)：XH 项目级契约入口（仓库根，不进入文档站）
- [`spec/writing-guide.md`](../../../spec/writing-guide.md)：SPEC 写作与验证规则

## API 与实现证据

- [API inventory](../../api/inventory.md) 与 [OpenAPI](../../../spec/protocol/http/openapi.yaml) 是路由与 JSON 字段的权威来源。
- 审批、checkpoint 与 revert 的设计证据由对应测试与 `spec/` 契约承载，本文档站不复制细节。

## 开发博客

- [blog/](blog/README.md)：为什么这么设计、踩过哪些坑（日期命名，不占 DEV 编号）。

## 英文册

英文册 [`en/`](../en/INDEX.md) 只收录已翻译篇目；MVP 前以中文为唯一写作语言，en 允许落后，
补齐节奏见 [DEV-030 §2](DEV-030-documentation-layout-and-frontmatter.md)。
