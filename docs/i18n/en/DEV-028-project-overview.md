---
title: DEV-028 - Project Overview
category: dev-guide
sidebar_order: 0
lang: en
sidebar_group: "Project Overview"
status: active
created: 2026-11-29
updated: 2026-11-30
doc_type: runbook
---

# DEV-028: Xihe Project Overview

This page is the **documentation-site entry**. It answers only "what is this?" and
"where should I start?". Repository-level installation steps, the stack list, and the
capability-status table live in [README.md](../../../README.md); this page does not copy
the README body, so the two cannot drift independently.

## 1. What Xihe Is

Xihe is a general-purpose multi-agent collaboration platform.
People and Agents are roles on a team, each with responsibilities and permission
boundaries, rather than "a person using a tool while the tool executes".

Three platform planes each own one concern:

| Plane | Responsibility |
|---|---|
| Control Plane | Authentication, permissions, audit, routing, and MCP reverse proxy |
| Agent | LLM orchestration, tool selection, memory, and skill assembly |
| Runtime | Process and file execution inside a constrained workspace |

For the subject and authorization model, see
[DEV-037](DEV-037-authorization-model.md),
[DEV-038](DEV-038-authorization-vocabulary.md), and
[DEV-040](DEV-040-agent-identity.md).

## 2. Current Status

The project is under active development: APIs and data structures may change, and
production use is not recommended.
The capability overview is a single table in [README.md §4](../../../README.md); this
page does not repeat status labels.

The shortest runnable path is also in README §1; `mise run dev:host` is the only daily
entry point.

## 3. Read by Role

- **First run**:
  [DEV-002 Developer Guide](DEV-002-developer-guide.md),
  [DEV-033 First Run](DEV-033-first-run-gold-path.md).
- **Overall architecture**:
  [DEV-001 System Architecture](DEV-001-system-architecture.md).
- **Change the UI**:
  [DEV-010 UI Architecture](DEV-010-ui-architecture.md).
- **Change the Agent**:
  [DEV-013 Agent Architecture](../zh-Hans/DEV-013-agent-architecture.md) (zh).
- **Change the Control Plane**:
  [DEV-014 CP Architecture](../zh-Hans/DEV-014-control-plane-architecture.md) (zh).
- **Change the Runtime**:
  [DEV-015 Runtime Architecture](../zh-Hans/DEV-015-runtime-architecture.md) (zh).
- **Write tests**:
  [DEV-020 E2E](DEV-020-e2e-test-strategy.md),
  [DEV-021 Integration](DEV-021-integration-test-strategy.md),
  [DEV-022 Unit](DEV-022-unit-test-strategy.md).
- **Write docs or contracts**:
  [DEV-030 Documentation Rules](DEV-030-documentation-layout-and-frontmatter.md),
  [DEV-034 Contract Map](DEV-034-spec-contract-map.md),
  [DEV-035 API Design](DEV-035-api-design.md).
- **Use the product**:
  [USER-001 User Guide](USER-001-user-guide.md).

Terminology follows [DEV-032](DEV-032-terminology.md): one word means one thing within
a document.

## 4. Repository Entry and Documentation Site

| Entry | Use |
|---|---|
| Repository root `README.md` | First run, stack, and feature status |
| Repository root `README.zh-Hans.md` | Chinese version of the same entry |
| This documentation-site page | Role-based navigation |
| [INDEX.md](INDEX.md) | Full numbered list; pure navigation, not rendered by the site |

Both root READMEs are real files, not symlinks, and are outside the documentation-site
scan face. The rule is in [DEV-030 §1.1](DEV-030-documentation-layout-and-frontmatter.md).

## 5. License

Apache-2.0.

## Further Reading

- [DEV-001: System Architecture](DEV-001-system-architecture.md)
- [DEV-002: Developer Guide](DEV-002-developer-guide.md)
- [DEV-032: Terminology](DEV-032-terminology.md)
- [DEV-034: Contract Map for the Four Spec Surfaces](DEV-034-spec-contract-map.md)
