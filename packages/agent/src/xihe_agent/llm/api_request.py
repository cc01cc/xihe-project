"""Strict API request templates. Stored source is never changed or repaired."""

from __future__ import annotations

import copy
import json
import math
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from xihe_agent.llm.error_classification import LLM_PROVIDER_UNREACHABLE
from xihe_agent.log_redact import redact_text


class ApiRequestError(RuntimeError):
    """Safe, classified failure; never includes provider body or credentials."""

    def __init__(self, code: str, status: int = 400, detail: str | None = None, retryable: bool = False):
        self.code = {
            "LLM_PROVIDER_INVALID_RESPONSE": "AGENT_STREAM_FAILED",
            "LLM_PROVIDER_STREAM_TRUNCATED": "AGENT_STREAM_FAILED",
            "LLM_PROVIDER_TIMEOUT": LLM_PROVIDER_UNREACHABLE,
            "LLM_PROVIDER_ERROR": "AGENT_STREAM_FAILED",
        }.get(code, code)
        # task-111: a bounded, redacted diagnostic fragment travels with the
        # dedicated terminal code; it is never a provider body or credentials.
        self.detail = redact_text(detail)[:256] if detail else None
        self.status = status
        # task-27/Q-45: CONTEXT_OVERFLOW is the one transport failure the caller may
        # retry by compacting; everything else stays non-retryable as before.
        self.retryable = retryable
        super().__init__(self.code)

    @property
    def terminal_code(self) -> str:
        if self.code in {
            "INVALID_JSON",
            "DUPLICATE_JSON_KEY",
            "INVALID_REQUEST_SHAPE",
            "MALFORMED_XH_TOKEN",
            "UNKNOWN_VARIABLE",
            "MISSING_VARIABLE",
            "WRONG_VARIABLE_TYPE",
            "WRONG_VARIABLE_LOCATION",
            "VARIABLE_IN_OBJECT_KEY",
            "RUNTIME_FIELD_CONFLICT",
        }:
            return "CONTEXT_BUILD_FAILED"
        return self.code


@dataclass(frozen=True)
class StreamEvents:
    done: tuple[str, ...] = ()
    start: tuple[str, ...] = ()
    block_start: tuple[str, ...] = ()
    block_delta: tuple[str, ...] = ()
    block_stop: tuple[str, ...] = ()
    message_delta: tuple[str, ...] = ()
    text_delta: tuple[str, ...] = ()
    reasoning_delta: tuple[str, ...] = ()
    complete: tuple[str, ...] = ()
    error: tuple[str, ...] = ()
    ping: tuple[str, ...] = ()
    event_prefix: str = ""

    @classmethod
    def from_mapping(cls, value: Any) -> StreamEvents:
        if not isinstance(value, dict):
            raise ValueError("wire.streamEvents must be an object")

        def names(key: str) -> tuple[str, ...]:
            raw = value.get(key, [])
            if not isinstance(raw, list) or any(not isinstance(item, str) or not item for item in raw):
                raise ValueError(f"wire.streamEvents.{key} must be a string array")
            return tuple(raw)

        prefix = value.get("eventPrefix", "")
        if not isinstance(prefix, str):
            raise ValueError("wire.streamEvents.eventPrefix must be a string")
        return cls(
            done=names("done"),
            start=names("start"),
            block_start=names("blockStart"),
            block_delta=names("blockDelta"),
            block_stop=names("blockStop"),
            message_delta=names("messageDelta"),
            text_delta=names("textDelta"),
            reasoning_delta=names("reasoningDelta"),
            complete=names("complete"),
            error=names("error"),
            ping=names("ping"),
            event_prefix=prefix,
        )

    def has(self, names: tuple[str, ...], value: str | None) -> bool:
        return value is not None and value in names


@dataclass(frozen=True)
class WireProfile:
    renderer: str
    parser: str
    history: str
    vision_renderer: str | None
    events: StreamEvents


_SHAPE_PROFILES: dict[str, WireProfile] = {}
_SHAPE_AUTH_SCHEMES: dict[str, str] = {}


def _registry_entries(registry_path: str | Path | None = None) -> list[Any]:
    registry = Path(registry_path) if registry_path is not None else Path(__file__).with_name("api-input-types.json")
    try:
        definitions = json.loads(registry.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise RuntimeError(f"API Type registry is unavailable: {registry}") from exc
    if not isinstance(definitions, list):
        raise RuntimeError("API Type registry must be an array")
    return definitions


def _wire_profile(wire: Any) -> WireProfile:
    if not isinstance(wire, dict):
        raise ValueError("wire profile must be an object")
    renderer = wire.get("renderer")
    parser = wire.get("parser")
    history = wire.get("history")
    vision_renderer = wire.get("visionRenderer")
    if (
        not isinstance(renderer, str)
        or not renderer
        or not isinstance(parser, str)
        or not parser
        or not isinstance(history, str)
        or not history
        or (vision_renderer is not None and (not isinstance(vision_renderer, str) or not vision_renderer))
    ):
        raise ValueError("wire profile renderer/parser/history must be non-blank strings")
    return WireProfile(
        renderer=renderer,
        parser=parser,
        history=history,
        vision_renderer=vision_renderer,
        events=StreamEvents.from_mapping(wire.get("streamEvents")),
    )


def _shape_profile(shape: str) -> WireProfile:
    if not _SHAPE_PROFILES:
        for definition in _registry_entries():
            if not isinstance(definition, dict) or not isinstance(definition.get("shape"), str):
                continue
            wire = definition.get("wire")
            if not isinstance(wire, dict):
                continue
            profile = _wire_profile(wire)
            _SHAPE_PROFILES[definition["shape"]] = profile
            auth_scheme = definition.get("authScheme")
            if isinstance(auth_scheme, str):
                _SHAPE_AUTH_SCHEMES[definition["shape"]] = auth_scheme
    return _SHAPE_PROFILES.get(shape, WireProfile(shape, shape, shape, None, StreamEvents()))


def _auth_scheme_for_shape(shape: str) -> str:
    _shape_profile(shape)
    return _SHAPE_AUTH_SCHEMES.get(shape, "bearer")


@dataclass(frozen=True)
class ChatApiType:
    id: str
    path: str
    input_field: str
    shape: str
    version: int = 1
    auth_scheme: str = ""
    wire: WireProfile | None = None

    def __post_init__(self) -> None:
        if not self.auth_scheme:
            object.__setattr__(self, "auth_scheme", _auth_scheme_for_shape(self.shape))
        if self.wire is None:
            object.__setattr__(self, "wire", _shape_profile(self.shape))

    @property
    def _profile(self) -> WireProfile:
        if self.wire is None:
            raise RuntimeError("Chat API Type wire profile is missing")
        return self.wire

    @property
    def renderer(self) -> str:
        return self._profile.renderer

    @property
    def parser(self) -> str:
        return self._profile.parser

    @property
    def history(self) -> str:
        return self._profile.history

    @property
    def stream_events(self) -> StreamEvents:
        return self._profile.events


def _conversation_container(request_shape: Any) -> str:
    if not isinstance(request_shape, str):
        raise ValueError("requestShape must be a string")
    input_fallback = ""
    for raw in request_shape.split(","):
        path = raw.strip()
        if not path:
            continue
        leaf = path.rsplit(".", 1)[-1]
        if leaf in {"messages", "contents"}:
            return path
        if path == "input":
            input_fallback = path
    return input_fallback


def load_chat_types(registry_path: str | Path | None = None) -> dict[str, ChatApiType]:
    definitions = _registry_entries(registry_path)
    result: dict[str, ChatApiType] = {}
    for definition in definitions:
        if not isinstance(definition, dict) or definition.get("operation") != "chat":
            continue
        api_type_id = definition.get("apiTypeId")
        version = definition.get("version")
        path = definition.get("path")
        shape = definition.get("shape")
        auth_scheme = definition.get("authScheme")
        wire = definition.get("wire")
        if (
            not isinstance(api_type_id, str)
            or not api_type_id
            or not isinstance(version, int)
            or version < 1
            or not isinstance(path, str)
            or not path.startswith("/")
            or not isinstance(shape, str)
            or not shape
            or not isinstance(auth_scheme, str)
            or not auth_scheme
            or not isinstance(wire, dict)
        ):
            raise RuntimeError(f"Invalid chat API Type definition: {api_type_id!r}")
        input_field = _conversation_container(definition.get("requestShape"))
        if not input_field:
            raise RuntimeError(f"Chat API Type has no conversation container: {api_type_id}")
        renderer = wire.get("renderer")
        parser = wire.get("parser")
        history = wire.get("history")
        vision_renderer = wire.get("visionRenderer")
        if (
            not isinstance(renderer, str)
            or not renderer
            or not isinstance(parser, str)
            or not parser
            or not isinstance(history, str)
            or not history
            or (vision_renderer is not None and (not isinstance(vision_renderer, str) or not vision_renderer))
        ):
            raise RuntimeError(f"Chat API Type wire profile is invalid: {api_type_id}")
        result[api_type_id] = ChatApiType(
            id=api_type_id,
            path=path,
            input_field=input_field,
            shape=renderer,
            version=version,
            auth_scheme=auth_scheme,
            wire=_wire_profile(wire),
        )
    if not result:
        raise RuntimeError("API Type registry contains no chat entries")
    return result


CHAT_TYPES = load_chat_types()

# Wire-shape families. These are profile identifiers returned by registry data; no
# registry id or request field is inferred from a literal in this module.
SHAPE_CHAT_COMPLETIONS = "chat-completions"
SHAPE_ANTHROPIC_MESSAGES = "anthropic-messages"
SHAPE_RESPONSES = "responses"
# PLAN-0632 Gate G-0: the model-visible surface of a chat run is exactly the slots in this
# registry. Adding a context component elsewhere (builder.py) does NOT reach the model; a new
# piece of context needs a slot here, the mirror entry in CP (ApiRequestValidator.SCALARS) and
# an entry in spec/fixtures/xh-variables.json - both sides test against that fixture.
# `skill_catalog` (PLAN-0628) and `agent_memory` (PLAN-0629) are declared ahead of their
# producers: the values are supplied per run by ``_xh_context_slots`` in api/chat.py, which
# returns "" until those components land. Declared-but-empty is legal; a *missing* value is
# still MISSING_VARIABLE (never silently blank).
VARIABLES = {
    "user_input": str,
    "agent_instructions": str,
    "skill_catalog": str,
    "agent_memory": str,
    "rag_context": str,
    "model": str,
    "tools": list,
    "conversation_history": list,
}


def uses_rag_context(source: str) -> bool:
    """Walk strict JSON tokens; escaped literals never activate retrieval."""

    def walk(node: Any) -> bool:
        if isinstance(node, str):
            return ("variable", "rag_context") in tokenize(node)
        if isinstance(node, list):
            return any(walk(item) for item in node)
        if isinstance(node, dict):
            return any(walk(key) or walk(value) for key, value in node.items())
        return False

    return walk(strict_json(source))


def _rag_location(parsed: dict[str, Any], api_type: ChatApiType, path: tuple[Any, ...]) -> bool:
    """Frozen PLAN-0416 path whitelist, mirrored by CP ApiRequestValidator."""
    if len(path) < 3 or path[0] != api_type.input_field or type(path[1]) is not int:
        return False
    record = parsed[api_type.input_field][path[1]]
    if not isinstance(record, dict):
        return False
    if api_type.renderer == SHAPE_RESPONSES:
        return len(path) == 3 and path[2] == "content" and record.get("role") in {"user", "assistant", "tool"}
    if record.get("role") not in (
        {"user", "assistant"} if api_type.renderer == SHAPE_ANTHROPIC_MESSAGES else {"user", "assistant", "tool"}
    ):
        return False
    if api_type.renderer == SHAPE_CHAT_COMPLETIONS:
        return len(path) == 3 and path[2] == "content"
    if len(path) != 5 or path[2] != "content" or type(path[3]) is not int:
        return False
    block = record["content"][path[3]]
    if not isinstance(block, dict):
        return False
    return (block.get("type") == "text" and path[4] == "text") or (
        block.get("type") == "tool_result" and path[4] == "content"
    )


def chat_type(type_id: Any, version: Any, operation: Any = "chat") -> ChatApiType:
    if operation != "chat":
        raise ApiRequestError("API_TYPE_OPERATION_MISMATCH")
    result = CHAT_TYPES.get(type_id) if isinstance(type_id, str) else None
    if result is None or type(version) is not int or version != result.version:
        raise ApiRequestError("PROVIDER_API_TYPE_UNSUPPORTED")
    return result


def shape_for_type(type_id: Any) -> str | None:
    """Registry lookup from an apiType id to its native-history profile.

    Unknown or non-string ids yield None so callers stay fail-closed.
    """
    api_type = CHAT_TYPES.get(type_id) if isinstance(type_id, str) else None
    return api_type.history if api_type is not None else None


def strict_json(source: str) -> Any:
    def pairs(items: list[tuple[str, Any]]) -> dict[str, Any]:
        result: dict[str, Any] = {}
        for key, value in items:
            if key in result:
                raise ApiRequestError("DUPLICATE_JSON_KEY")
            result[key] = value
        return result

    def constant(_value: str) -> Any:
        raise ApiRequestError("INVALID_JSON")

    def decimal(value: str) -> float:
        result = float(value)
        if not math.isfinite(result):
            raise ApiRequestError("INVALID_JSON")
        return result

    try:
        return json.loads(source, object_pairs_hook=pairs, parse_constant=constant, parse_float=decimal)
    except (ValueError, TypeError, RecursionError) as exc:
        raise ApiRequestError("INVALID_JSON") from exc


def tokenize(value: str) -> list[tuple[str, str]]:
    parts: list[tuple[str, str]] = []
    literal = ""
    i = 0
    while i < len(value):
        escaped = value.startswith("$${", i)
        if not escaped and not value.startswith("${", i):
            literal += value[i]
            i += 1
            continue
        start = i + (3 if escaped else 2)
        end = value.find("}", start)
        name = value[start:end] if end >= 0 else value[start:]
        is_xh = name == "xh" or name.startswith("xh.")
        if end < 0:
            if is_xh and not escaped:
                raise ApiRequestError("MALFORMED_XH_TOKEN")
            literal += value[i:]
            break
        if escaped:
            literal += "${" + name + "}"
        elif is_xh:
            if not re.fullmatch(r"xh\.[a-z_]+", name):
                raise ApiRequestError("MALFORMED_XH_TOKEN")
            key = name[3:]
            if key not in VARIABLES:
                raise ApiRequestError("UNKNOWN_VARIABLE")
            if literal:
                parts.append(("literal", literal))
                literal = ""
            parts.append(("variable", key))
        else:
            literal += value[i : end + 1]
        i = end + 1
    if literal:
        parts.append(("literal", literal))
    return parts


def render_request(source: str, api_type: ChatApiType, values: dict[str, Any]) -> dict[str, Any]:
    parsed = strict_json(source)
    if not isinstance(parsed, dict):
        raise ApiRequestError("INVALID_REQUEST_SHAPE")

    def resolve(name: str) -> Any:
        if name not in values:
            raise ApiRequestError("MISSING_VARIABLE")
        result = values[name]
        if not isinstance(result, VARIABLES[name]):
            raise ApiRequestError("WRONG_VARIABLE_TYPE")
        return copy.deepcopy(result)

    def walk(node: Any, path: tuple[Any, ...]) -> Any:
        if isinstance(node, str):
            output = ""
            for kind, name in tokenize(node):
                if kind == "literal":
                    output += name
                    continue
                if VARIABLES[name] is not str:
                    raise ApiRequestError("WRONG_VARIABLE_LOCATION")
                if name == "model" and (path != ("model",) or node != "${xh.model}"):
                    raise ApiRequestError("WRONG_VARIABLE_LOCATION")
                if name == "rag_context" and not _rag_location(parsed, api_type, path):
                    raise ApiRequestError("WRONG_VARIABLE_LOCATION")
                output += resolve(name)
            return output
        if isinstance(node, list):
            output_list: list[Any] = []
            for index, item in enumerate(node):
                parts = tokenize(item) if isinstance(item, str) else []
                if len(parts) == 1 and parts[0][0] == "variable" and parts[0][1] in {"tools", "conversation_history"}:
                    name = parts[0][1]
                    allowed = ("tools",) if name == "tools" else (api_type.input_field,)
                    if path != allowed:
                        raise ApiRequestError("WRONG_VARIABLE_LOCATION")
                    output_list.extend(resolve(name))
                else:
                    output_list.append(walk(item, (*path, index)))
            return output_list
        if isinstance(node, dict):
            result = {}
            for key, value in node.items():
                if any(kind == "variable" for kind, _ in tokenize(key)):
                    raise ApiRequestError("VARIABLE_IN_OBJECT_KEY")
                if not path:
                    if key == "model" and value != "${xh.model}":
                        raise ApiRequestError("RUNTIME_FIELD_CONFLICT")
                    if key == "tools" and (
                        not isinstance(value, list) or not value or any(item != "${xh.tools}" for item in value)
                    ):
                        raise ApiRequestError("RUNTIME_FIELD_CONFLICT")
                    if key.lower().replace("_", "").replace("-", "") in {
                        "apikey",
                        "authorization",
                        "credentials",
                        "credential",
                        "endpoint",
                        "headers",
                        "baseurl",
                    }:
                        raise ApiRequestError("RUNTIME_FIELD_CONFLICT")
                result[key] = walk(value, (*path, key))
            return result
        return node

    result = walk(parsed, ())
    validate_body(result, api_type)
    return result


def validate_body(body: dict[str, Any], api_type: ChatApiType) -> None:
    if not isinstance(body.get("model"), str) or not body["model"]:
        raise ApiRequestError("INVALID_REQUEST_SHAPE")
    if not isinstance(body.get(api_type.input_field), list) or not body[api_type.input_field]:
        raise ApiRequestError("INVALID_REQUEST_SHAPE")
    if "stream" in body and type(body["stream"]) is not bool:
        raise ApiRequestError("INVALID_REQUEST_SHAPE")
    if body.get("n", 1) != 1:
        raise ApiRequestError("INVALID_REQUEST_SHAPE")
    for record in body[api_type.input_field]:
        if not isinstance(record, dict):
            raise ApiRequestError("INVALID_REQUEST_SHAPE")
        if api_type.renderer == SHAPE_RESPONSES and record.get("type") in {
            "function_call",
            "function_call_output",
            "reasoning",
        }:
            if record["type"] != "reasoning" and not isinstance(record.get("call_id"), str):
                raise ApiRequestError("INVALID_REQUEST_SHAPE")
            continue
        roles = (
            {"user", "assistant"}
            if api_type.renderer == SHAPE_ANTHROPIC_MESSAGES
            else {"user", "assistant", "system", "developer", "tool"}
        )
        if record.get("role") not in roles:
            raise ApiRequestError("INVALID_REQUEST_SHAPE")
        content = record.get("content")
        if not isinstance(content, (str, list)) and not (
            record.get("role") == "assistant" and record.get("tool_calls")
        ):
            raise ApiRequestError("INVALID_REQUEST_SHAPE")
        if record.get("role") == "tool" and not isinstance(record.get("tool_call_id"), str):
            raise ApiRequestError("INVALID_REQUEST_SHAPE")
    if api_type.renderer == SHAPE_ANTHROPIC_MESSAGES and (
        type(body.get("max_tokens")) is not int or body["max_tokens"] < 1
    ):
        raise ApiRequestError("INVALID_REQUEST_SHAPE")
    if api_type.renderer == SHAPE_RESPONSES and any(
        key in body for key in ("previous_response_id", "background", "context_management")
    ):
        raise ApiRequestError("INVALID_REQUEST_SHAPE")


def validate_snapshot(data: dict[str, Any]) -> tuple[ChatApiType, dict[str, Any]]:
    forbidden = {
        "agentprincipalid",
        "principalid",
        "agentpermissionid",
        "agentpermissions",
        "permissionsnapshot",
        "permissionsnapshotid",
        "grant",
        "grants",
        "grantids",
        "permission",
        "permissions",
        "permissionids",
        "perms",
        "permsnapshot",
        "capability",
        "capabilities",
        "capabilityids",
        "roleid",
        "roleids",
    }

    def authority_fields(value: Any) -> bool:
        if isinstance(value, dict):
            return any(
                str(key).replace("_", "").lower() in forbidden or authority_fields(item) for key, item in value.items()
            )
        return isinstance(value, list) and any(authority_fields(item) for item in value)

    if (
        authority_fields(data)
        or not isinstance(data.get("content"), str)
        or not isinstance(data.get("instructions", ""), str)
    ):
        raise ApiRequestError("INVALID_REQUEST")
    snapshot = data.get("contextTemplateSnapshot")
    if not isinstance(snapshot, dict) or not isinstance(snapshot.get("template"), dict):
        raise ApiRequestError("API_TYPE_REBIND_REQUIRED", 409)
    template = snapshot["template"]
    api_type = chat_type(snapshot.get("apiTypeId"), snapshot.get("apiTypeVersion"))
    if (
        snapshot.get("layer") not in {"instance", "workspace", "user"}
        or not isinstance(snapshot.get("templateId"), str)
        or type(snapshot.get("version")) is not int
        or snapshot["version"] < 1
        or snapshot.get("templateId") != template.get("id")
        or type(template.get("version")) is not int
        or snapshot.get("version") != template.get("version")
        or api_type.id != template.get("apiTypeId")
        or type(template.get("apiTypeVersion")) is not int
        or api_type.version != template.get("apiTypeVersion")
        or template.get("status") != "published"
        or not isinstance(template.get("bodySource"), str)
        or not data.get("providerConnectionId")
        or snapshot.get("providerConnectionId") != data.get("providerConnectionId")
        or type(data.get("connectionRevision")) is not int
        or type(snapshot.get("connectionRevision")) is not int
        or snapshot.get("connectionRevision") != data.get("connectionRevision")
        or not data.get("provider")
        or not data.get("model")
        or not data.get("credentialLease")
    ):
        raise ApiRequestError("API_TYPE_TEMPLATE_MISMATCH", 409)
    return api_type, snapshot
