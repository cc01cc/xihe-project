"""C4 regression, retargeted after task-1203 retired litellm.

The original file (`test_litellm_log_privacy.py`) guarded a library whose
`token_counter` helper formatted the whole message payload at DEBUG::

    messages in token_counter: ..., text in token_counter: {"messages": [...]}

litellm is gone (task-1203), so three things changed and nothing was deleted:

1. The loguru boundary redaction still owns the fallback for *any* dependency
   that formats a payload into the record text — that test is unchanged.
2. The "does not reach the agent log" test can no longer call the library.
   It now feeds the same leaked record text through a real stdlib logger wired
   into the same loguru sink, proving the redaction holds for the record
   *shape* rather than for one library's call site.
3. The former "main pins the LiteLLM loggers to WARNING" test is inverted:
   `xihe_agent.main` must not pin those loggers any more, because there is no
   LiteLLM runtime left to silence. Keeping the pin would be a compat layer
   (D-1953).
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

    task-1203: this used to call `litellm.token_counter(...)`. The library is
    gone, so the record is emitted directly through a stdlib logger that
    propagates into the loguru sink — the same wiring `main.py` installs for
    every library logger.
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
    """task-1203 / D-1953: the composition root must not carry the old WARNING floor.

    The floor existed only to silence a library that is no longer imported. A
    leftover pin would be a compatibility shim with nothing behind it.
    """
    source = _MAIN_SOURCE.read_text(encoding="utf-8")

    assert "LiteLLM" not in source
    assert "litellm" not in source
    for name in ("LiteLLM", "LiteLLM Router", "LiteLLM Proxy"):
        assert not re.search(rf'getLogger\(\s*"{re.escape(name)}"', source)
