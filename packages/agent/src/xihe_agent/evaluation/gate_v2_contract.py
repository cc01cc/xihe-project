"""PLAN-0540 gate v2 wire contract: schema models, constants, identity checks.

Split out of `gate_v2.py` (task-1268) so the evaluation engine and the
operator-facing CLI (`__main__`) can share one contract module without
pulling in the whole evaluator. Behavior moved verbatim; wire shapes stay
byte-identical. `gate_v2` re-exports every public name below so existing
imports keep working.
"""

from __future__ import annotations

import json
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from xihe_agent.evaluation.gate import (
    EXIT_CODES,
    STATE_GATE_ERROR,
    GateConfigError,
)

GATE_SCHEMA_VERSION = 2
SUPPORTED_REPORT_SCHEMA = 2
LANES = {"invariant", "behavior"}
TASK_STATUSES = {"passed", "failed", "not_evaluated"}
THRESHOLD_TYPES = {"zero_failure", "behavior_rate_min", "not_evaluated_le_baseline"}
THRESHOLD_SCOPES = {"invariant", "behavior", "all"}
INFRA_REASONS = {"infra_insufficient", "missing_trace", "non_terminal_run"}
EXPECTED_TASK_STATUS_METRIC = "expected_task_status"


class ThresholdV2(BaseModel):
    model_config = ConfigDict(extra="forbid")

    metric_id: str
    type: str
    scope: str = "all"
    value: float | None = None
    min_valid: int | None = None
    expected_attempts: int | None = None
    owner: str
    rationale: str
    source: str
    repeat_window: str


class GateConfigV2(BaseModel):
    model_config = ConfigDict(extra="forbid")

    schema_version: int
    threshold_set_version: str
    max_age: str
    dataset_version: str
    dataset_hash: str
    scorer_version: str
    mode: str
    required_evaluated_task_ids: list[str] = Field(min_length=1)
    expected_not_evaluated_task_ids: list[str] = Field(default_factory=list)
    expected_not_evaluated_reasons: list[str] = Field(default_factory=list)
    thresholds: list[ThresholdV2] = Field(min_length=1)


class GateFailureV2(BaseModel):
    model_config = ConfigDict(extra="forbid")

    task_id: str
    assertion_id: str | None = None
    metric_id: str
    error_code: str | None = None


class GateNotEvaluatedV2(BaseModel):
    model_config = ConfigDict(extra="forbid")

    task_id: str
    reason_code: str


class DiagnosticRefV2(BaseModel):
    model_config = ConfigDict(extra="forbid")

    task_id: str
    eval_run_id: str
    run_id: str | None = None


class GateResultV2(BaseModel):
    model_config = ConfigDict(extra="forbid")

    schema_version: int = GATE_SCHEMA_VERSION
    state: str
    exit_code: int
    candidate_commit: str | None = None
    baseline_ref: str | None = None
    dataset_version: str | None = None
    scorer_version: str | None = None
    threshold_set_version: str | None = None
    evaluated_at: str
    failures: list[GateFailureV2] = Field(default_factory=list)
    not_evaluated: list[GateNotEvaluatedV2] = Field(default_factory=list)
    diagnostic_refs: list[DiagnosticRefV2] = Field(default_factory=list)
    error_code: str | None = None


def load_config_v2(path: Path) -> GateConfigV2:
    if not path.is_file():
        raise GateConfigError(f"gate config not found: {path}")
    try:
        return GateConfigV2.model_validate(json.loads(path.read_text(encoding="utf-8")))
    except (json.JSONDecodeError, ValidationError) as exc:
        raise GateConfigError(f"gate config invalid: {exc}") from exc


def _error(
    code: str, *, evaluated_at: str, threshold_set_version: str | None = None
) -> GateResultV2:
    return GateResultV2(
        state=STATE_GATE_ERROR,
        exit_code=EXIT_CODES[STATE_GATE_ERROR],
        evaluated_at=evaluated_at,
        threshold_set_version=threshold_set_version,
        error_code=code,
    )


def _parse_timestamp(value: Any) -> datetime | None:
    try:
        parsed = datetime.fromisoformat(str(value).replace("Z", "+00:00"))
    except ValueError:
        return None
    return parsed if parsed.tzinfo else parsed.replace(tzinfo=UTC)


def _identity_error(
    report: dict[str, Any],
    config: GateConfigV2,
    *,
    max_age: Any,
    now: datetime,
    baseline: bool,
) -> str | None:
    prefix = "baseline_" if baseline else ""
    if report.get("schema_version") != SUPPORTED_REPORT_SCHEMA:
        return f"{prefix}report_schema_incompatible"
    if report.get("dataset_version") != config.dataset_version:
        return f"{prefix}dataset_version_mismatch"
    if report.get("dataset_hash") != config.dataset_hash:
        return f"{prefix}dataset_hash_mismatch"
    if report.get("scorer_version") != config.scorer_version:
        return f"{prefix}scorer_version_mismatch"
    if report.get("mode") != config.mode:
        return f"{prefix}mode_mismatch"
    if str(report.get("lane")) not in LANES:
        return f"{prefix}lane_invalid"
    created_at = _parse_timestamp(report.get("created_at"))
    if created_at is None:
        return f"{prefix}report_timestamp_invalid"
    if now - created_at > max_age:
        return f"{prefix}report_stale"
    return None
