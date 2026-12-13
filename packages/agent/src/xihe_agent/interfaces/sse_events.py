# GENERATED FILE — DO NOT EDIT DIRECTLY.
# Source: spec/protocol/event-stream.schema.json
# SSE event payload schemas shared with packages/ui/src/types/generated/sseEvents.d.ts.
# ruff: noqa: N815
from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, ConfigDict


class TokenPayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    content: str
    type: Literal["token"] | None = None
    hint: Literal["text", "reasoning"] | None = None
    run_id: str | None = None
    runId: str | None = None


class ToolCallPayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    tool: str
    toolCallId: str
    type: Literal["tool_call"] | None = None
    arguments: dict[str, Any] | None = None
    origin: str | None = None
    run_id: str | None = None
    runId: str | None = None


class ToolResultPayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    tool: str
    toolCallId: str
    type: Literal["tool_result"] | None = None
    result: str | dict[str, Any] | list[Any] | float | bool | None = None
    origin: str | None = None
    status: Literal["completed", "failed", "refused"] | None = None
    refusalCode: str | None = None
    resultTruncated: bool | None = None
    resultBytes: int | None = None
    run_id: str | None = None
    runId: str | None = None


class ApprovalRequestPayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    requestId: str
    runId: str
    sessionId: str
    tool: str
    state: str
    type: Literal["approval_request"] | None = None
    workspaceId: str | None = None
    action: str | None = None
    details: str | None = None
    argumentsHash: str | None = None
    expiresAt: str | int | float | None = None
    origin: str | None = None
    replayed: bool | None = None
    modeAtGrant: str | None = None


class ApprovalDecidedPayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    approvalId: str
    type: Literal["approval_decided"] | None = None
    decision: str | None = None
    approved: bool | None = None
    runId: str | None = None


class DerivedStateChangedPayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    sessionId: str
    runId: str
    state: str
    at: str
    type: Literal["derived_state_changed"] | None = None


class StatusPayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    status: str
    type: Literal["status"] | None = None
    run_id: str | None = None
    runId: str | None = None


class UsagePayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    type: Literal["usage"] | None = None
    runId: str | None = None
    inputTokens: int | None = None
    outputTokens: int | None = None
    totalTokens: int | None = None
    cacheReadInputTokens: int | None = None
    source: str | None = None
    usage: dict[str, Any] | None = None


class LlmUsagePayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    inputTokens: int
    outputTokens: int
    totalTokens: int
    source: Literal["real", "estimated", "fallback"]
    type: Literal["llm_usage"] | None = None
    cacheReadInputTokens: int | None = None


class TransportProgressPayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    stage: str
    type: Literal["transport_progress"] | None = None
    runId: str | None = None
    run_id: str | None = None
    attempt: int | None = None


class TransportAttemptPayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    type: Literal["transport_attempt"] | None = None
    runId: str | None = None
    run_id: str | None = None
    attempt: int | None = None
    outcome: str | None = None


class ErrorPayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    type: Literal["error"] | None = None
    code: str | None = None
    error: str | None = None
    detail: str | None = None
    details: str | None = None
    requestId: str | None = None
    runId: str | None = None
    run_id: str | None = None
    provider: str | None = None
    model: str | None = None
    retryable: bool | None = None
    outcome: str | None = None


class DonePayload(BaseModel):
    model_config = ConfigDict(extra="allow")

    type: Literal["done"] | None = None
    outcome: str | None = None
    runId: str | None = None
    run_id: str | None = None
    requestId: str | None = None
    errorCode: str | None = None
    synthetic: bool | None = None
    agentContextTruncation: dict[str, Any] | None = None


SSE_EVENT_MODELS: dict[str, type[BaseModel]] = {
    "token": TokenPayload,
    "tool_call": ToolCallPayload,
    "tool_result": ToolResultPayload,
    "approval_request": ApprovalRequestPayload,
    "approval_decided": ApprovalDecidedPayload,
    "derived_state_changed": DerivedStateChangedPayload,
    "status": StatusPayload,
    "usage": UsagePayload,
    "llm_usage": LlmUsagePayload,
    "transport_progress": TransportProgressPayload,
    "transport_attempt": TransportAttemptPayload,
    "error": ErrorPayload,
    "done": DonePayload,
}
