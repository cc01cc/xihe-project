"""Pure sizing helpers extracted from context/builder.py (task-1335).

Moved verbatim; builder re-exports them so existing imports keep resolving.
"""

from __future__ import annotations

import json
from typing import Any

from xihe_agent.interfaces.message import TextMessage


def _safe_utf8(text: str, limit: int) -> tuple[str, bool]:
    raw = text.encode("utf-8")
    if len(raw) <= limit:
        return text, False
    return raw[:limit].decode("utf-8", errors="ignore"), True


def _tokens(messages: list[TextMessage], counter: Any) -> int:
    payload = []
    for message in messages:
        body = message.content
        if message.role == "ai" and message.tool_calls:
            body += json.dumps(
                [
                    {"id": call.call_id, "name": call.tool_name, "arguments": call.arguments}
                    for call in message.tool_calls
                ],
                ensure_ascii=False,
            )
        payload.append({"role": message.role, "content": body})
    if counter is not None:
        return counter.estimate_messages(payload)
    return sum(len(item["content"]) // 4 for item in payload)


def _limit_inbound_history(messages: Any) -> tuple[list[Any], Any]:
    """Component-layer entry for the inbound caps (delegates to the one production helper).

    BL-289: the WARN and the ``Truncation`` object are produced by
    ``inbound_limits.truncate_for_run`` — the same call the real chat path uses — so a component
    build and a real run can never report different numbers. This builder has no production caller
    today; the **real truncation point is ``api/chat.py``** (``context.messages``), so do not read a
    component's ``truncation`` as evidence that a real run was capped. The function is kept because
    the component contract still needs to be tested.
    """
    from xihe_agent.context.inbound_limits import truncate_for_run

    return truncate_for_run(messages)

def _take_newest(groups: list[list[TextMessage]], budget: int, counter: Any) -> tuple[list[TextMessage], bool]:
    chosen: list[list[TextMessage]] = []
    for group in reversed(groups):
        candidate = [*group, *(message for selected in chosen for message in selected)]
        if _tokens(candidate, counter) > max(0, budget):
            break
        chosen.insert(0, group)
    return [message for group in chosen for message in group], len(chosen) != len(groups)
