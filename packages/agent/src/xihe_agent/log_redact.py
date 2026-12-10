"""Log redaction at the loguru serialization boundary (PLAN-196 M1)."""

import re
from typing import Any

REDACTED = "***redacted***"

_VALUE_PATTERNS = [
    re.compile(r"Bearer\s+[A-Za-z0-9._~+/=-]+", re.IGNORECASE),
    re.compile(r"Authorization:\s*[A-Za-z0-9._~+/=*\-]+", re.IGNORECASE),
    re.compile(r"x-xh-run-lease:\s*[A-Za-z0-9._~+/=*\-]+", re.IGNORECASE),
    re.compile(r"eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+"),
    re.compile(
        r"-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----",
        re.DOTALL,
    ),
]

_SENSITIVE_KEY = re.compile(
    r"^(token|key|secret|password|passwd|authorization|auth|cookie|"
    r"access_?token|refresh_?token|api_?key|service_?token|client_?secret|"
    r"pkce|verifier|content|messages|prompt|question|answer)$",
    re.IGNORECASE,
)

# A token-counting helper used to log `messages in token_counter: ...` /
# `text in token_counter: ...` at DEBUG with the full payload. That library is
# gone (task-1203), but these boundary patterns stay as the fallback for any
# dependency that formats a message payload into the log text.
_TOKEN_COUNTER_PAYLOAD = re.compile(
    r"(?i)((?:messages|text) in token_counter:\s*).*$",
)
_QUOTED_CONTENT = re.compile(
    r"""(?i)(["']content["']\s*:\s*)(["'])(?:\\.|(?!\2).)*\2""",
)


def redact_text(text: str) -> str:
    for pattern in _VALUE_PATTERNS:
        text = pattern.sub(REDACTED, text)
    text = _TOKEN_COUNTER_PAYLOAD.sub(lambda match: f"{match.group(1)}{REDACTED}", text)
    return _QUOTED_CONTENT.sub(
        lambda match: f"{match.group(1)}{match.group(2)}{REDACTED}{match.group(2)}",
        text,
    )


def redact_value(value: Any, depth: int = 0) -> Any:
    if depth > 6:
        return value
    if isinstance(value, str):
        return redact_text(value)
    if isinstance(value, dict):
        return {k: REDACTED if _SENSITIVE_KEY.match(str(k)) else redact_value(v, depth + 1) for k, v in value.items()}
    if isinstance(value, list):
        return [redact_value(v, depth + 1) for v in value]
    if isinstance(value, tuple):
        return tuple(redact_value(v, depth + 1) for v in value)
    return value


def _redact_text_leaf(value: str) -> str:
    """Redact one string leaf, preserving its concrete type.

    loguru 0.8.0 stores ``record["template"]`` as ``str(message)`` (plain ``str``, measured);
    ``record["message"]`` is also plain ``str``. The subclass branch keeps a str subclass a
    str subclass should a future loguru version introduce one, instead of silently downgrading
    it to ``str`` — callers that rely on subclass behaviour would otherwise break.
    """
    redacted = redact_text(value)
    if redacted == value:
        return value
    if type(value) is str:
        return redacted
    try:
        return type(value)(redacted)
    except (TypeError, ValueError):
        return redacted


def patch_record(record: Any) -> None:
    # Cover every string leaf of the record instead of a hand-written key list: loguru 0.8.0
    # added ``record["template"]`` (the unformatted message, see _logger.py:2168) and a key
    # list written against 0.7.3 would silently miss it again the next time a version adds a
    # field. Type-driven iteration covers message/template/function/module/name today and any
    # future str field for free.
    #
    # Deliberately NOT recursive over the whole record: ``record["exception"]`` is a
    # RecordException namedtuple and ``file``/``level``/``process``/``thread`` are namedtuple-like
    # objects with ``__slots__``. Rebuilding them as plain tuple/list would break loguru's
    # attribute access (``record["exception"].type``) and the sink formatter.
    for key, value in list(record.items()):
        if isinstance(value, str):
            record[key] = _redact_text_leaf(value)
        elif isinstance(value, dict):
            record[key] = redact_value(value)
