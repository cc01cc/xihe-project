"""Agent logging wiring: env->level normalization, loguru handlers (task-1268).

Split out of `main.py` (the composition root). Behavior moved verbatim;
`main` re-exports the names it previously defined here.
"""

import logging
import os
import sys
from contextlib import suppress

from loguru import logger

from xihe_agent.app_state import get_env
from xihe_agent.log_redact import patch_record as _redact_patch


def get_log_level_env(*names: str, default: str) -> str:
    for name in names:
        value = get_env(name)
        if value is not None:
            return value
    return default


def normalize_agent_log_level(level_name: str) -> str:
    normalized = level_name.strip().lower()
    if normalized in {"trace", "debug", "info", "warning", "error", "critical"}:
        return normalized
    if normalized == "warn":
        return "warning"
    return "info"


def resolve_python_log_level(level_name: str) -> int:
    normalized = normalize_agent_log_level(level_name)
    if normalized == "trace":
        return logging.DEBUG
    return getattr(logging, normalized.upper(), logging.INFO)


AGENT_LOG_LEVEL = normalize_agent_log_level(get_log_level_env("XIHE_LOG_LEVEL_AGENT", "XIHE_LOG_LEVEL", default="info"))

_log_dir = get_env("XIHE_LOG_DIR") or "logs"
os.makedirs(_log_dir, exist_ok=True)


# Route stdlib logging from libraries (uvicorn, langchain, etc.) to loguru
class _InterceptHandler(logging.Handler):
    def emit(self, record: logging.LogRecord) -> None:
        logger_opt = logger.opt(depth=6, exception=record.exc_info)
        logger_opt.log(record.levelno, record.getMessage())


logging.basicConfig(handlers=[_InterceptHandler()], level=0, force=True)

with suppress(ValueError):
    logger.remove(0)  # Remove default stderr handler

logger.configure(patcher=_redact_patch)
logger.add(sys.stderr, level=AGENT_LOG_LEVEL.upper())
logger.add(
    os.path.join(_log_dir, "agent.log"),
    rotation="100 MB",
    retention=7,
    level=AGENT_LOG_LEVEL.upper(),
    serialize=True,
)


# Override log level from CP ConfigService
_APPLIED_LOG_LEVEL = AGENT_LOG_LEVEL


def _configure_log_level(level_name: str) -> None:
    global _APPLIED_LOG_LEVEL
    level = normalize_agent_log_level(level_name)
    if level == _APPLIED_LOG_LEVEL:
        return  # PLAN-0307 T2.15: idempotent so the periodic reload is cheap
    log_dir = get_env("XIHE_LOG_DIR") or "logs"
    logger.remove()
    logger.add(sys.stderr, level=level.upper())
    logger.add(
        os.path.join(log_dir, "agent.log"),
        rotation="100 MB",
        retention=7,
        level=level.upper(),
        serialize=True,
    )
    _APPLIED_LOG_LEVEL = level
