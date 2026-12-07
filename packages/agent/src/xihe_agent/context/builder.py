"""Build ordered provider-neutral messages from a frozen template snapshot."""

import re
import uuid
from typing import Any

from xihe_agent.context.builder_components import _render
from xihe_agent.context.builder_sizing import (
    _limit_inbound_history,  # noqa: F401  re-exported
    _take_newest,  # noqa: F401  re-exported
    _tokens,
)
from xihe_agent.interfaces.chat_run_context import (
    BuildContext,
    ChatRunContext,
    ComponentResult,
    ContextBuildError,
)
from xihe_agent.interfaces.message import TextMessage

_MARKER = re.compile(r"\{\{component:([^{}]+)\}\}")


def build_context(run: ChatRunContext, tools: list[Any], current_prompt: str, token_counter: Any = None) -> BuildContext:
    template = run.template_snapshot["template"]
    document = template.get("document")
    components = {str(uuid.UUID(item["instanceId"])).lower(): item for item in template["components"]}
    if not isinstance(document, str):
        raise ContextBuildError("template document must be text")
    nodes: list[tuple[str, str]] = []
    last = 0
    for match in _MARKER.finditer(document):
        marker = match.group(1)
        try:
            canonical = str(uuid.UUID(marker)).lower()
        except (ValueError, AttributeError) as exc:
            raise ContextBuildError(f"invalid component marker UUID: {marker}") from exc
        if canonical != marker.lower() or marker.lower() not in components:
            raise ContextBuildError(f"unknown component marker: {marker}")
        if match.start() > last:
            text = document[last : match.start()]
            if "{{" in text or "}}" in text:
                raise ContextBuildError("malformed or unsupported template marker")
            nodes.append(("text", text))
        nodes.append(("component", marker.lower()))
        last = match.end()
    if "{{" in document[last:] or "}}" in document[last:]:
        raise ContextBuildError("malformed or unsupported template marker")
    if last < len(document):
        nodes.append(("text", document[last:]))
    messages: list[TextMessage] = []
    results: list[ComponentResult] = []
    for node_type, value in nodes:
        if node_type == "text":
            if value:
                messages.append(TextMessage("system", value))
            continue
        result, resolved = _render(components[value], run, tools, token_counter)
        results.append(result)
        messages.extend(resolved)
    if current_prompt:
        messages.append(TextMessage("human", current_prompt))
    # Count the final message sequence once; component estimates describe the
    # same payload and are diagnostic metadata, not an additional budget.
    estimate = _tokens(messages, token_counter)
    return BuildContext(tuple(messages), tuple(results), estimate)
