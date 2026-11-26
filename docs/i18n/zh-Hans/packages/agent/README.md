---
title: "@xihe/agent"
category: dev-guide
lang: zh-Hans
sidebar_group: "@xihe/agent"
sidebar_order: 4
---

# xihe-agent

LangChain/LangGraph Agent 服务，为 xihe 平台提供 AI Agent 运行时。

## Agent Worker Registry（已移除）

Agent Worker Registry 已于 2026-11-26 移除（task-1205，用户裁定）。

移除理由：它是**进程级**单位（PLAN-0588 决策 #16），没有 `workspaceId` / `userId` / `runId`，
因此无法做租约、计量与审计；它与「LLM 出口收敛到 CP 代发」的前提直接冲突（是 `litellm` 的最后一条
非摘要出网路径），且今天没有任何用户可见功能（`useRegistry` 默认 `false`、UI 无入口、CP 零调用）。

随之下线的文件：`src/xihe_agent/registry/`、`src/xihe_agent/api/registry.py`，以及三条
`GET|POST /internal/v1/agent/registry/workers*` 路由。配置键 `agent-runtime.useRegistry` /`workersDir` 的消费方已不存在（键本身的下线见 follow-up 卡）。`XIHE_USE_REGISTRY` 自始没有消费者（BL-543）。
