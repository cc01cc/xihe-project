"""Regression guard: a dependency that formats a payload at DEBUG must not leak it.

A dependency can format the whole message payload at DEBUG through a
`token_counter` helper::

    messages in token_counter: ..., text in token_counter: {"messages": [...]}

Three invariants hold for any such dependency, not just one library:

1. The loguru boundary redaction still owns the fallback for *any* dependency
   that formats a payload into the record text — that test is unchanged.
2. The "does not reach the agent log" test calls no library.
   It feeds the same leaked record text through a real stdlib logger wired
   into the same loguru sink, proving the redaction holds for the record
   *shape* rather than for one library's call site.
3. `xihe_agent.main` must not pin per-library loggers to WARNING: there is no
   such runtime to silence. Keeping the pin would be a shim with nothing
   behind it, so the composition root names no library logger at all.
   The assertions below read the composition-root source directly.
"""

import json
import logging
import re
from pathlib import Path

from loguru import logger

from xihe_agent.log_redact import REDACTED, patch_record, redact_text

CANARY = "XIHE-E2E-ASK-9f3a-user-question-and-answer-body"

_MAIN_SOURCE = Path(__file__).resolve().parents[2] / "src" / "xihe_agent" / "main.py"


def test_token_counter_record_is_redacted_at_loguru_boundary():
    record = (
        "messages in token_counter: None, text in token_counter: "
        + json.dumps({"messages": [{"role": "user", "content": CANARY}]})
    )

    redacted = redact_text(record)

    assert CANARY not in redacted
    assert REDACTED in redacted
    assert "messages in token_counter:" in redacted


def test_dependency_debug_payload_does_not_reach_agent_log(tmp_path):
    """A third-party DEBUG record formatted with the payload must be redacted.

    No library call is involved: the record is emitted through a stdlib logger
    that propagates into the loguru sink — the same wiring `main.py` installs
    for every library logger. That keeps the assertion on the record shape
    rather than on one library's call site.
    """
    sink = tmp_path / "agent.log"
    logger.configure(patcher=patch_record)
    handler_id = logger.add(sink, serialize=True, level="DEBUG")

    library_logger = logging.getLogger("XiheTestDependencyTokenCounter")
    previous_level = library_logger.level
    previous_propagate = library_logger.propagate
    previous_handlers = library_logger.handlers[:]
    library_logger.setLevel(logging.DEBUG)
    library_logger.propagate = True
    library_logger.handlers = []
    try:
        library_logger.debug(
            "messages in token_counter: %s, text in token_counter: %s",
            None,
            json.dumps({"messages": [{"role": "user", "content": CANARY}]}),
        )
    finally:
        library_logger.handlers = previous_handlers
        library_logger.propagate = previous_propagate
        library_logger.setLevel(previous_level)
        logger.remove(handler_id)

    content = sink.read_text(encoding="utf-8")
    assert "messages in token_counter" in content, "DEBUG record did not reach the loguru sink"
    assert CANARY not in content


def test_main_does_not_pin_litellm_loggers():
    """The composition root must not carry a per-library WARNING floor.

    The floor would exist only to silence a library that is not imported; a
    leftover pin would be a shim with nothing behind it.
    """
    source = _MAIN_SOURCE.read_text(encoding="utf-8")

    assert "LiteLLM" not in source
    assert "litellm" not in source
    for name in ("LiteLLM", "LiteLLM Router", "LiteLLM Proxy"):
        assert not re.search(rf'getLogger\(\s*"{re.escape(name)}"', source)
