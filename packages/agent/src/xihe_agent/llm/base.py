import os
from collections.abc import AsyncIterator, Mapping, Sequence
from typing import TYPE_CHECKING, Any

from langchain_core.language_models.chat_models import BaseChatModel
from langchain_core.messages import AIMessage, AIMessageChunk, BaseMessage
from langchain_core.outputs import ChatGeneration, ChatGenerationChunk, ChatResult
from langchain_core.runnables import Runnable
from langchain_core.tools import BaseTool
from pydantic import BaseModel

if TYPE_CHECKING:
    from xihe_agent.config_client import ConfigClient

from xihe_agent.interfaces.llm import LLMProvider, LLMRequest, LLMToken
from xihe_agent.llm.provider_config import (
    ENV_PROVIDER_KEY_MAP,
    PROVIDER_DEFAULTS,
    ProviderName,
    _provider_for_model,
    default_api_base,
    env_api_key,
    fallback_provider_configs,
    parse_llm_profile,
    parse_model_params,
    resolve_provider_base_url,
)

__all__ = [
    "ENV_PROVIDER_KEY_MAP",
    "LLMConfig",
    "LLMRouteConfigError",
    "LLMProvider",
    "MockChatModel",
    "PROVIDER_DEFAULTS",
    "ProviderName",
    "create_llm",
    "default_api_base",
    "env_api_key",
    "fallback_provider_configs",
    "parse_llm_profile",
    "parse_model_params",
    "resolve_provider_base_url",
]


class LLMRouteConfigError(RuntimeError):
    """Resolved route would silently fall back to a provider default endpoint (PLAN-0364 M3)."""


def _normalize_outbound_messages(messages: Sequence[BaseMessage]) -> list[BaseMessage]:
    """Canonicalize message content before it reaches the provider wire.

    LangChain can aggregate a reasoning-only assistant turn into a pure-string content
    list (e.g. ``[""]``). Providers such as Xiaomi MiMo reject that shape with HTTP 400
    ("Invalid request parameters"), even though ``content: ""`` is accepted. XH's
    canonical shape is a string (empty when the turn only carried tool calls), so
    collapse pure-string lists here.

    Structured content blocks (images/audio) are left untouched so multimodal requests
    keep working; providers accept those block lists.
    """
    normalized: list[BaseMessage] = []
    for message in messages:
        content = message.content
        if isinstance(content, list):
            text_parts = [item for item in content if isinstance(item, str)]
            if len(text_parts) == len(content):
                normalized.append(message.model_copy(update={"content": "".join(text_parts)}))
                continue
        normalized.append(message)
    return normalized


def _stream_token_text(content: Any) -> str:
    """Flatten a streaming chunk's content into the LLMToken text contract.

    Providers normally stream plain strings; structured content blocks are
    flattened to their text fields so `LLMToken.content` stays a `str`.
    """
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        parts: list[str] = []
        for item in content:
            if isinstance(item, str):
                parts.append(item)
            elif isinstance(item, dict) and isinstance(item.get("text"), str):
                parts.append(item["text"])
        return "".join(parts)
    return str(content) if content else ""


def _normalize_message_dict(message: Mapping[str, Any]) -> Mapping[str, Any]:
    """Collapse a pure-string ``content`` list on an already-serialized wire message."""
    content = message.get("content")
    if isinstance(content, list) and all(isinstance(item, str) for item in content):
        return {**message, "content": "".join(content)}
    return message


# PLAN-0371 (BL-19): only Anthropic needs the replayed thinking chain on tool turns;
# every other wire route gets assistant reasoning stripped before it leaves the process.
_ANTHROPIC_ROUTE_MARKERS = ("anthropic/", "claude/", "claude-")


def _keeps_reasoning(model: str, *route_values: str) -> bool:
    """Whether replayed ``reasoning_content`` must be retained for this route.

    Anthropic requires the same-chain thinking blocks across tool turns; the replay
    is delivered as ``additional_kwargs["reasoning_content"]`` (the only outbound
    channel — ``thinking`` content blocks are already skipped upstream).
    """
    for value in route_values:
        if value.strip().lower() in {"anthropic", "claude"}:
            return True
    return model.strip().lower().startswith(_ANTHROPIC_ROUTE_MARKERS)


def _strip_reasoning_content(messages: Sequence[BaseMessage]) -> list[BaseMessage]:
    """Drop replayed reasoning from assistant messages (PLAN-0371 / BL-19).

    Only the ``reasoning_content`` key is removed; every other ``additional_kwargs``
    entry, the message order and the content shape stay untouched.
    """
    stripped: list[BaseMessage] = []
    for message in messages:
        if isinstance(message, AIMessage) and "reasoning_content" in message.additional_kwargs:
            additional_kwargs = {
                key: value for key, value in message.additional_kwargs.items() if key != "reasoning_content"
            }
            stripped.append(message.model_copy(update={"additional_kwargs": additional_kwargs}))
        else:
            stripped.append(message)
    return stripped




class LLMConfig(BaseModel):
    provider: str = "deepseek"
    route_provider: str = ""
    api_key: str = ""
    api_base: str = ""
    model: str = ""
    timeout: float = 60.0
    max_tokens: int = 4096
    temperature: float = 0.7

    def with_model(self, model: str) -> "LLMConfig":
        return LLMConfig(
            provider=self.provider,
            route_provider=self.route_provider,
            api_key=self.api_key,
            api_base=self.api_base,
            model=model or self.model,
            timeout=self.timeout,
            max_tokens=self.max_tokens,
            temperature=self.temperature,
        )

    @classmethod
    def from_env(cls) -> "LLMConfig":
        """Offline fallback only (PLAN-0307 T1.3).

        The primary path is :meth:`from_config_client` (CP effective config).
        This constructor is used **only** when CP config is unavailable/not
        provided (`config or LLMConfig.from_env()`), and its env keys are
        deliberately *not* part of the SSOT config registry — see the
        env↔config key mapping table in
        `internal/A03-xihe/docs/config-architecture-2026-09.md` §2.5.
        """
        provider_str = os.getenv("XIHE_LLM_PROVIDER", "")
        model = os.getenv("XIHE_MODEL", "")
        if not provider_str and model:
            provider_str = _provider_for_model(model)

        provider = provider_str or "mock"

        api_key = env_api_key(provider)

        defaults = PROVIDER_DEFAULTS.get(provider, {})
        api_base = os.getenv("XIHE_API_BASE", "") or defaults.get("api_base", "")
        if not model:
            model = os.getenv("XIHE_MODEL", "") or defaults.get("model", "")

        return cls(
            provider=provider,
            api_key=api_key,
            api_base=api_base.rstrip("/"),
            model=model,
            timeout=float(os.getenv("XIHE_LLM_TIMEOUT", "60")),
            max_tokens=int(os.getenv("XIHE_MAX_TOKENS", "4096")),
            temperature=float(os.getenv("XIHE_TEMPERATURE", "0.7")),
        )

    @classmethod
    def from_config_client(cls, cc: "ConfigClient") -> "LLMConfig":
        """Build from the process-level pulled `model-config` effective entries."""
        return cls.from_entries(cc.get_domain("model-config"))

    @classmethod
    def from_entries(cls, entries: Mapping[str, str]) -> "LLMConfig":
        """Build from the `model-config` effective entries (PLAN-0504).

        PLAN-0307 T2.7: per-run overrides are merged into a run-local entry map
        by the caller; this method stays pure and never writes back.

        The only identity source is the whole `profile` unit; the legacy
        `defaultProvider`/`defaultModel`/`{provider}Model` reads and the
        config-layer base URLs are retired (no compat). With no profile there
        is no implicit default — the provider stays empty so readiness is
        fail-closed (decision #10). The offline env path stays in
        :meth:`from_env`.
        """
        profile = parse_llm_profile(entries.get("profile"))
        provider = profile["providerId"] if profile else ""
        model = profile["model"] if profile else ""

        # PLAN-0307 decision #21 / PLAN-0504 decision #9: config holds no
        # credentials and no base URLs; the env fallback (offline/dev) is the
        # only non-grant source here. The normal per-run path is the provider
        # connection lease (grant carries apiKey/baseUrl/model).
        api_key = env_api_key(provider) if provider else ""
        defaults = PROVIDER_DEFAULTS.get(provider, {})
        api_base = os.getenv("XIHE_API_BASE", "") or defaults.get("api_base", "")

        # PLAN-0523 T3.6 (决策 #13): the layer-global sampling keys
        # (timeout/maxTokens/temperature) are retired with the CP schema keys
        # and the V69 cleanup migration — no compat reads. Sampling overrides
        # come only from the per-model `modelParams` map (parse_model_params).
        return cls(
            provider=provider,
            api_key=api_key,
            api_base=api_base.rstrip("/"),
            model=model,
        )


def _to_langchain_messages(messages: list[dict[str, Any]]) -> list[BaseMessage]:
    """Convert normalized LLMRequest messages into LangChain message objects."""
    from langchain_core.messages import HumanMessage, SystemMessage, ToolMessage

    result: list[BaseMessage] = []
    for msg in messages:
        role = msg.get("role", "")
        content = msg.get("content", "")
        if role == "human":
            result.append(HumanMessage(content=content))
        elif role == "ai":
            result.append(AIMessage(content=content))
        elif role == "system":
            result.append(SystemMessage(content=content))
        elif role == "tool":
            result.append(ToolMessage(content=content, tool_call_id=msg.get("tool_call_id", "")))
    return result


class MockChatModel(BaseChatModel, LLMProvider):
    _bound_tools: list[BaseTool] = []

    def bind_tools(
        self,
        tools: Sequence[BaseTool | dict[str, Any] | type | Any],
        *,
        tool_choice: str | None = None,
        **kwargs: Any,
    ) -> Runnable:
        valid_tools: list[BaseTool] = []
        for t in tools:
            if isinstance(t, BaseTool):
                valid_tools.append(t)
        new = MockChatModel()
        new._bound_tools = valid_tools
        return new

    async def complete(self, request: LLMRequest) -> str:
        messages = _to_langchain_messages(request.messages)
        result = await self.ainvoke(messages)
        return str(result.content)

    async def stream_complete(self, request: LLMRequest) -> AsyncIterator[LLMToken]:
        messages = _to_langchain_messages(request.messages)
        async for chunk in self.astream(messages):
            token_text = _stream_token_text(chunk.content)
            if token_text:
                yield LLMToken(content=token_text)

    def with_model(self, model: str) -> LLMProvider:
        return MockChatModel()

    def _generate(
        self,
        messages: list[BaseMessage],
        stop: list[str] | None = None,
        run_manager: Any | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        content = f"Mock response to: {messages[-1].content[:50] if messages else 'no messages'}"
        msg = AIMessage(content=content)
        if self._bound_tools:
            tool_names = [t.name for t in self._bound_tools]
            msg.additional_kwargs["tools_available"] = tool_names
        return ChatResult(generations=[ChatGeneration(message=msg)])

    async def _agenerate(
        self,
        messages: list[BaseMessage],
        stop: list[str] | None = None,
        run_manager: Any | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        return self._generate(messages, stop, run_manager, **kwargs)

    async def _astream(
        self,
        messages: list[BaseMessage],
        stop: list[str] | None = None,
        run_manager: Any | None = None,
        **kwargs: Any,
    ) -> AsyncIterator[ChatGenerationChunk]:
        content = f"Mock response to: {messages[-1].content[:50] if messages else 'no messages'}"
        for char in content:
            yield ChatGenerationChunk(message=AIMessageChunk(content=char))

    @property
    def _llm_type(self) -> str:
        return "xihe-mock"


def create_llm(config: LLMConfig | None = None) -> "MockChatModel":
    """Build a local chat model for offline/dev paths.

    task-1203: real chat egress is CP-mediated (`ApiChatModel` + `ApiSender`), so
    there is no provider SDK model left to build here. Non-mock providers have no
    local transport any more — asking for one is a wiring error, not a fallback
    (D-1953). Mock stays for tests and offline runs.
    """
    cfg = config or LLMConfig.from_env()
    if cfg.provider == "mock":
        return MockChatModel()
    raise LLMRouteConfigError(
        f"no local transport for provider '{cfg.provider}': chat egress goes through CP "
        "(ApiChatModel + ApiSender); build one of those instead"
    )
