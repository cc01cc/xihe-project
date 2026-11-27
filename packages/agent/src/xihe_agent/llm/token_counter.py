"""Token counting for context management (PLAN-294 decisions #5/#11/#12).

Two channels with distinct roles:
  - local estimation (this module) decides whether to compact BEFORE a call;
  - provider-reported usage (llm_usage events) is the calibration truth and
    updates after every call.

Tokenizer resolution is data-driven (task-1203, D-1956): ``choose_encoding``
maps a model id prefix onto a tiktoken encoding. OpenAI families use
``o200k_base``; everything else uses ``cl100k_base``, which is the encoding those
providers were measured with. All estimates are directionally safe for
compaction triggering (overestimation only compresses earlier); provider truth
recalibrates via usage events.

Known deviation: ``deepseek-chat`` measured 228 tokens on the retired SDK table
vs 244 with ``o200k_base`` and 304 with ``cl100k_base`` — no encoding matches
exactly. It is deliberately mapped to ``cl100k_base`` (304), i.e. ~33% MORE. That
direction is the safe side: overestimation compresses earlier, never later
(see ``evidence/2026-11-26-remove-litellm/tokenizer-counts.txt`` — the dir name
keeps its historical label, the reading inside is what matters).
"""

from typing import Any

from loguru import logger

# Order matters: the first prefix that matches wins. Keep OpenAI families (which
# really are o200k) ahead of the generic fallback.
_ENCODING_BY_PREFIX: tuple[tuple[tuple[str, ...], str], ...] = (
    (("gpt-4o", "gpt-4.1", "gpt-5", "o1", "o3", "o4", "text-embedding-3"), "o200k_base"),
)
_FALLBACK_ENCODING = "cl100k_base"

_ENCODINGS: dict[str, Any] = {}


def choose_encoding(model: str | None) -> str:
    """Return the tiktoken encoding name for ``model`` (data-driven, no SDK)."""
    lowered = (model or "").strip().lower()
    for prefixes, encoding in _ENCODING_BY_PREFIX:
        if any(lowered.startswith(prefix) for prefix in prefixes):
            return encoding
    return _FALLBACK_ENCODING


def _encoding(name: str):
    if name not in _ENCODINGS:
        import tiktoken

        _ENCODINGS[name] = tiktoken.get_encoding(name)
    return _ENCODINGS[name]


def _o200k_encoding():
    """Kept for callers that asked for the conservative OpenAI estimate."""
    return _encoding("o200k_base")


class TokenCounter:
    """Estimates token counts for the model bound to this counter."""

    def __init__(self, tokenizer_ref: str | None = None, model: str | None = None):
        self._tokenizer_ref = tokenizer_ref
        self._model = model

    def estimate_text(self, text: str) -> int:
        encoding = choose_encoding(self._model)
        try:
            return len(_encoding(encoding).encode(text))
        except Exception as e:
            logger.debug("tiktoken encode failed ({}); o200k estimate", e)
            return len(_o200k_encoding().encode(text))

    def estimate_messages(self, messages: list[dict[str, Any]]) -> int:
        """Estimate the provider-visible payload size for a message array."""
        encoding = choose_encoding(self._model)
        try:
            # Provider wire overhead per message plus one priming token; the same
            # shape the retired SDK table accounted for, so budgets keep the same
            # magnitude.
            total = 3
            for message in messages:
                total += 3
                content = message.get("content")
                if isinstance(content, str):
                    total += len(_encoding(encoding).encode(content))
                elif isinstance(content, list):
                    total += len(_encoding(encoding).encode(str(content)))
                for value in message.values():
                    if isinstance(value, str):
                        total += len(_encoding(encoding).encode(value))
            return total
        except Exception as e:
            logger.debug("messages estimate failed ({}); char/4 estimate", e)
            total = 0
            for m in messages:
                content = m.get("content")
                if isinstance(content, str):
                    total += len(content) // 4
            return total
