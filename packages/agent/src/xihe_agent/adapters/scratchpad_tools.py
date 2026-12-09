"""CP-owned multi-notebook Scratchpad tools (task-2205).

The Agent never chooses an owner or container id: CP derives the effective data subject from the
verified run. Every notebook-scoped verb names a notebookId obtained from overview/create.
Notebook text is untrusted working material and never auto-enters context.
"""

import json
from collections.abc import Awaitable, Callable
from typing import Any

from loguru import logger

from xihe_agent.interfaces.context import AgentContext
from xihe_agent.interfaces.tool import BaseAgentTool, ToolSpec

SCRATCHPAD_CLIENT_KEY = "_scratchpad_client"
ScratchpadClient = Callable[[str, dict[str, Any]], Awaitable[dict[str, Any]]]

STATUS_OK = "ok"
STATUS_ERROR = "error"
CODE_INVALID_ARGUMENT = "INVALID_ARGUMENT"
CODE_UNAVAILABLE = "SCRATCHPAD_CLIENT_UNAVAILABLE"
CODE_TRANSPORT = "SCRATCHPAD_TRANSPORT"
TTL_OPTIONS = {3, 7, 14}
READ_MODES = {"lines", "paragraphs", "skip_empty", "sampled", "search"}


def _result(envelope: dict[str, Any]) -> dict[str, Any]:
    return {
        "content": json.dumps(envelope, ensure_ascii=False, sort_keys=True, separators=(",", ":")),
        **envelope,
    }


def _error(code: str, message: str) -> dict[str, Any]:
    return _result({"status": STATUS_ERROR, "code": code, "message": message})


def _problem_code(error: BaseException) -> tuple[str, str] | None:
    code = getattr(error, "code", None)
    if isinstance(code, str) and code:
        return code, str(error)
    response = getattr(error, "response", None)
    if response is None:
        return None
    try:
        payload = response.json()
    except Exception:
        return None
    if not isinstance(payload, dict) or not isinstance(payload.get("code"), str):
        return None
    return payload["code"], str(payload.get("detail") or payload["code"])


def _is_int(value: Any) -> bool:
    # bool is an int subclass; a JSON true must never read as revision 1.
    return type(value) is int


class _ScratchpadTool(BaseAgentTool):
    @property
    def name(self) -> str:
        return self.spec.name

    @property
    def description(self) -> str:
        return self.spec.description

    async def _call(self, context: AgentContext, arguments: dict[str, Any]) -> dict[str, Any]:
        client = context.metadata.get(SCRATCHPAD_CLIENT_KEY)
        if not callable(client):
            return _error(CODE_UNAVAILABLE, "Scratchpad CP client is not available for this run")
        try:
            result = await client(self.name, arguments)
        except Exception as error:
            problem = _problem_code(error)
            if problem is not None:
                code, detail = problem
                logger.warning("Scratchpad CP call refused: tool={} code={}", self.name, code)
                return _error(code, detail)
            logger.warning(
                "Scratchpad CP call failed: tool={} failure={}",
                self.name,
                type(error).__name__,
            )
            return _error(CODE_TRANSPORT, f"{self.name} transport failure")
        return result if isinstance(result, dict) else _error(
            "SCRATCHPAD_PROTOCOL", "CP returned an invalid Scratchpad response"
        )


def _ttl_schema() -> dict[str, Any]:
    return {"type": "integer", "enum": [3, 7, 14], "default": 7}


def _write_preconditions(input: dict[str, Any]) -> str | None:
    if not _is_int(input.get("revision")) or input["revision"] < 0:
        return "revision from the last read is required"
    operation_key = input.get("operationKey")
    if not isinstance(operation_key, str) or not operation_key.strip():
        return "operationKey is required"
    if "ttlDays" in input and input["ttlDays"] not in TTL_OPTIONS:
        return "ttlDays must be 3, 7, or 14"
    return None


def _notebook_id(input: dict[str, Any]) -> str | None:
    value = input.get("notebookId")
    if not isinstance(value, str) or not value.strip():
        return "notebookId is required"
    return None


class ScratchpadCreateTool(_ScratchpadTool):
    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(
            name="scratchpad_create",
            description=(
                "Create an independent private notebook in your scratchpad container. "
                "The title is required; body may be empty. Retry the same operationKey with "
                "identical content to recover the created notebook."
            ),
            input_schema={
                "type": "object",
                "properties": {
                    "title": {"type": "string", "minLength": 1, "maxLength": 200},
                    "body": {"type": "string"},
                    "ttlDays": _ttl_schema(),
                    "operationKey": {"type": "string", "minLength": 1, "maxLength": 128},
                },
                "required": ["title", "operationKey"],
                "additionalProperties": False,
            },
        )

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        if not isinstance(input, dict):
            return _error(CODE_INVALID_ARGUMENT, "arguments must be an object")
        if not isinstance(input.get("title"), str) or not input["title"].strip():
            return _error(CODE_INVALID_ARGUMENT, "title is required")
        operation_key = input.get("operationKey")
        if not isinstance(operation_key, str) or not operation_key.strip():
            return _error(CODE_INVALID_ARGUMENT, "operationKey is required")
        if "ttlDays" in input and input["ttlDays"] not in TTL_OPTIONS:
            return _error(CODE_INVALID_ARGUMENT, "ttlDays must be 3, 7, or 14")
        if "body" in input and not isinstance(input["body"], str):
            return _error(CODE_INVALID_ARGUMENT, "body must be a string")
        return await self._call(context, input)


class ScratchpadAppendTool(_ScratchpadTool):
    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(
            name="scratchpad_append",
            description=(
                "Append Markdown to one notebook inside the caller's private scratchpad "
                "container. "
                "Pass notebookId from scratchpad_overview or scratchpad_create. "
                "Pass the revision you last read plus a unique operationKey. "
                "The same key with the same content is answered from the current document; "
                "a stale revision or a reused key with different content is refused. "
                "Notebook text never enters context automatically."
            ),
            input_schema={
                "type": "object",
                "properties": {
                    "notebookId": {"type": "string", "format": "uuid"},
                    "revision": {"type": "integer", "minimum": 0},
                    "operationKey": {"type": "string", "minLength": 1, "maxLength": 128},
                    "body": {"type": "string", "minLength": 1},
                    "ttlDays": _ttl_schema(),
                },
                "required": ["notebookId", "revision", "operationKey", "body"],
                "additionalProperties": False,
            },
        )

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        if not isinstance(input, dict):
            return _error(CODE_INVALID_ARGUMENT, "arguments must be an object")
        problem = _write_preconditions(input)
        if problem is not None:
            return _error(CODE_INVALID_ARGUMENT, problem)
        problem = _notebook_id(input)
        if problem is not None:
            return _error(CODE_INVALID_ARGUMENT, problem)
        if not isinstance(input.get("body"), str) or not input["body"].strip():
            return _error(CODE_INVALID_ARGUMENT, "body is required")
        return await self._call(context, input)


class ScratchpadImportTool(_ScratchpadTool):
    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(
            name="scratchpad_import",
            description=(
                "Copy a workspace text file into one notebook by reference. The content is "
                "appended server-side and never returned to the model. Requires an acting-user "
                "run because the file belongs to that user."
            ),
            input_schema={
                "type": "object",
                "properties": {
                    "notebookId": {"type": "string", "format": "uuid"},
                    "revision": {"type": "integer", "minimum": 0},
                    "operationKey": {"type": "string", "minLength": 1, "maxLength": 128},
                    "fileId": {"type": "string", "format": "uuid"},
                    "ttlDays": _ttl_schema(),
                },
                "required": ["notebookId", "revision", "operationKey", "fileId"],
                "additionalProperties": False,
            },
        )

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        if not isinstance(input, dict):
            return _error(CODE_INVALID_ARGUMENT, "arguments must be an object")
        problem = _write_preconditions(input)
        if problem is not None:
            return _error(CODE_INVALID_ARGUMENT, problem)
        problem = _notebook_id(input)
        if problem is not None:
            return _error(CODE_INVALID_ARGUMENT, problem)
        if not isinstance(input.get("fileId"), str) or not input["fileId"].strip():
            return _error(CODE_INVALID_ARGUMENT, "fileId is required")
        return await self._call(context, input)


class ScratchpadReplaceRangeTool(_ScratchpadTool):
    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(
            name="scratchpad_replace_range",
            description=(
                "Replace an inclusive 1-based line range of one notebook. Both ends must exist "
                "in the revision you last read; an out-of-range request writes nothing."
            ),
            input_schema={
                "type": "object",
                "properties": {
                    "notebookId": {"type": "string", "format": "uuid"},
                    "revision": {"type": "integer", "minimum": 0},
                    "operationKey": {"type": "string", "minLength": 1, "maxLength": 128},
                    "startLine": {"type": "integer", "minimum": 1},
                    "endLine": {"type": "integer", "minimum": 1},
                    "body": {"type": "string"},
                    "ttlDays": _ttl_schema(),
                },
                "required": ["notebookId", "revision", "operationKey",
                             "startLine", "endLine", "body"],
                "additionalProperties": False,
            },
        )

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        if not isinstance(input, dict):
            return _error(CODE_INVALID_ARGUMENT, "arguments must be an object")
        problem = _write_preconditions(input)
        if problem is not None:
            return _error(CODE_INVALID_ARGUMENT, problem)
        problem = _notebook_id(input)
        if problem is not None:
            return _error(CODE_INVALID_ARGUMENT, problem)
        for field in ("startLine", "endLine"):
            if not _is_int(input.get(field)) or input[field] < 1:
                return _error(CODE_INVALID_ARGUMENT, f"{field} must be a positive integer")
        if input["endLine"] < input["startLine"]:
            return _error(CODE_INVALID_ARGUMENT, "endLine must not precede startLine")
        if not isinstance(input.get("body"), str):
            return _error(CODE_INVALID_ARGUMENT, "body must be a string")
        return await self._call(context, input)


class ScratchpadClearTool(_ScratchpadTool):
    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(
            name="scratchpad_clear",
            description=(
                "Clear one notebook body after reading its current revision. The notebook "
                "stays readable and its row is retained."
            ),
            input_schema={
                "type": "object",
                "properties": {
                    "notebookId": {"type": "string", "format": "uuid"},
                    "revision": {"type": "integer", "minimum": 0},
                    "operationKey": {"type": "string", "minLength": 1, "maxLength": 128},
                    "ttlDays": _ttl_schema(),
                },
                "required": ["notebookId", "revision", "operationKey"],
                "additionalProperties": False,
            },
        )

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        if not isinstance(input, dict):
            return _error(CODE_INVALID_ARGUMENT, "arguments must be an object")
        problem = _write_preconditions(input)
        if problem is not None:
            return _error(CODE_INVALID_ARGUMENT, problem)
        problem = _notebook_id(input)
        if problem is not None:
            return _error(CODE_INVALID_ARGUMENT, problem)
        return await self._call(context, input)


class ScratchpadReadTool(_ScratchpadTool):
    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(
            name="scratchpad_read",
            description=(
                "Explicitly read a bounded, revision-bound view of one notebook. Modes: lines "
                "(default), paragraphs, skip_empty, sampled and search. Every read returns a "
                "cursor, revision and document statistics; a cursor from an older revision is "
                "refused instead of silently re-read."
            ),
            input_schema={
                "type": "object",
                "properties": {
                    "notebookId": {"type": "string", "format": "uuid"},
                    "mode": {
                        "type": "string",
                        "enum": ["lines", "paragraphs", "skip_empty", "sampled", "search"],
                    },
                    "fromLine": {"type": "integer", "minimum": 1},
                    "fromParagraph": {"type": "integer", "minimum": 1},
                    "maxLines": {"type": "integer", "minimum": 1, "maximum": 200},
                    "maxParagraphs": {"type": "integer", "minimum": 1, "maximum": 100},
                    "everyN": {"type": "integer", "minimum": 2, "maximum": 100},
                    "query": {"type": "string", "minLength": 1, "maxLength": 4096},
                    "cursorRevision": {"type": "integer", "minimum": 0},
                    "cursorLine": {"type": "integer", "minimum": 1},
                    "cursorParagraph": {"type": "integer", "minimum": 1},
                },
                "required": ["notebookId"],
                "additionalProperties": False,
            },
        )

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        arguments = {} if input is None else input
        if not isinstance(arguments, dict):
            return _error(CODE_INVALID_ARGUMENT, "arguments must be an object")
        mode = arguments.get("mode", "lines")
        problem = _notebook_id(arguments)
        if problem is not None:
            return _error(CODE_INVALID_ARGUMENT, problem)
        if mode not in READ_MODES:
            return _error(CODE_INVALID_ARGUMENT, "mode must be one of " + ", ".join(sorted(READ_MODES)))
        if mode == "search" and (
            not isinstance(arguments.get("query"), str) or not arguments["query"].strip()
        ):
            return _error(CODE_INVALID_ARGUMENT, "query is required in search mode")
        if mode == "sampled" and (
            not _is_int(arguments.get("everyN")) or arguments["everyN"] < 2
        ):
            return _error(CODE_INVALID_ARGUMENT, "everyN must be at least 2 in sampled mode")
        if "cursorLine" in arguments and "cursorParagraph" in arguments:
            return _error(
                CODE_INVALID_ARGUMENT,
                "a cursor carries a line or a paragraph position, not both",
            )
        return await self._call(context, arguments)


class ScratchpadOverviewTool(_ScratchpadTool):
    @property
    def spec(self) -> ToolSpec:
        return ToolSpec(
            name="scratchpad_overview",
            description=(
                "List the caller's scratchpad container and active notebooks with revision and "
                "metadata, without any body."
            ),
            input_schema={
                "type": "object",
                "properties": {},
                "additionalProperties": False,
            },
        )

    async def execute(self, input: dict[str, Any], context: AgentContext) -> dict[str, Any]:
        if input is not None and not isinstance(input, dict):
            return _error(CODE_INVALID_ARGUMENT, "arguments must be an object")
        return await self._call(context, {} if input is None else input)
