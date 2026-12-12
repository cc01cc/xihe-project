"""Chat API Type registry: wire profiles, registry loading and the frozen shape families.

The registry file (`api-input-types.json`) is the only source of renderer/parser/history
selection; nothing here infers a profile from a literal save for the documented fallback.
`llm/api_request.py` re-exports these names, so existing import paths keep resolving.
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any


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
