---
title: "@xihe/agent"
category: dev-guide
lang: en
sidebar_group: "@xihe/agent"
sidebar_order: 4
---

# xihe-agent

LangChain/LangGraph Agent service providing AI Agent runtime for the xihe platform.

## Agent Worker Registry (removed)

Agent Worker Registry was removed on 2026-11-26 (task-1205, user ruling).

Why it was removed: a worker is a **process-level** unit (PLAN-0588 decision #16) with no
`workspaceId` / `userId` / `runId`, so leases, metering and audit are impossible for it. It also
contradicts the decided CP-proxied LLM egress (it was the last non-summarize `litellm` egress
path), and it ships no user-visible feature today (`useRegistry` defaults to `false`, no UI entry,
zero CP callers).

Retired with it: `src/xihe_agent/registry/`, `src/xihe_agent/api/registry.py`, and the three
`GET|POST /internal/v1/agent/registry/workers*` routes. The config keys
`agent-runtime.useRegistry` / `workersDir` no longer have any consumer (retiring the keys
themselves is tracked by a follow-up card). `XIHE_USE_REGISTRY` never had a consumer (BL-543).
