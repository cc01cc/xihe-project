"""Bounded tool-output preview: the model/context wire size contract.

Split out of `tool_adapter.py` (task-1268). PLAN-0381 T2.3 froze these limits
(preview 4096 chars; command stdout/stderr budgets 3072/512) in
`spec/tool-output-contract.md`; this module is the one implementation of them.
Behavior moved verbatim; `tool_adapter` re-exports the public names.
"""

import json
from typing import Any

from loguru import logger

from xihe_agent.context.diagnostics import locate_command_payload

# PLAN-0381 M2 / T2.3（契约：plans/PLAN-0381-.../evidence/m2-contract.md §3）
# 模型与 context event 只携带有界 preview；边界恒生效，writer gate 只换形状。
# 冻结值见 spec/tool-output-contract.md：preview 4096 字符；命令结构化字段
# 预算 3072/512 字符（保证 exit_code/artifact_id 等骨架键存活且总长 <4096）。
RESULT_PREVIEW_LIMIT = 4096
COMMAND_STDOUT_PREVIEW_CHARS = 3072
COMMAND_STDERR_PREVIEW_CHARS = 512


def _dump_len(text: str) -> int:
    """compact JSON 编码后的字符数（含引号），用于字段预算判据。"""
    return len(json.dumps(text, ensure_ascii=False))


def _bound_command_field(value: str, budget: int) -> tuple[str, bool]:
    """Cut ``value`` + inline marker so its compact JSON encoding fits ``budget``.

    转义可把单字符放大到 6×（\\uXXXX），按观测比例迭代收缩——预算远大于
    marker，必然收敛（m2-contract.md §3）。
    """
    if _dump_len(value) <= budget:
        return value, False
    total = len(value)
    shown = max(1, min(len(value), budget))
    for _ in range(8):
        # PLAN-0670 T2c.3: a bounded preview must be loud — one greppable line, no artifact yet.
        logger.warning(
            "event=tool_output_truncated originalBytes={} keptBytes={} shownChars={}",
            len(value.encode("utf-8")),
            len(candidate_preview.encode("utf-8")) if (candidate_preview := value[:shown]) else 0,
            shown,
        )
        candidate = value[:shown] + f"[truncated: first {shown} of {total} chars]"
        dumped = _dump_len(candidate)
        if dumped <= budget:
            return candidate, True
        shown = max(1, shown * budget // dumped)
    # 预算 ≥512 时 marker+1 字符必然放下：兜底不可能超限。
    return value[:1] + f"[truncated: first 1 of {total} chars]", True


def _generic_truncation_marker(shown: int, total: int) -> str:
    return (
        f"\n[output truncated: first {shown} of {total} chars; "
        "no retained copy — re-query with a narrower range]"
    )


def _bound_generic_preview(content: str) -> tuple[str, dict[str, Any]]:
    if len(content) <= RESULT_PREVIEW_LIMIT:
        return content, {"truncated": False, "sizeBytes": len(content.encode("utf-8"))}
    total = len(content)
    shown = RESULT_PREVIEW_LIMIT
    marker = _generic_truncation_marker(shown, total)
    for _ in range(4):
        marker = _generic_truncation_marker(shown, total)
        new_shown = RESULT_PREVIEW_LIMIT - len(marker)
        if new_shown == shown:
            break
        shown = new_shown
    # 循环收敛后 marker 与 shown 必然对齐（shown 由 marker 长度定义，等式
    # 自洽），preview 恰好 ≤ RESULT_PREVIEW_LIMIT。
    shown = RESULT_PREVIEW_LIMIT - len(marker)
    preview = content[:shown] + marker
    return preview, {
        "truncated": True,
        "sizeBytes": len(content.encode("utf-8")),
        "status": "unavailable",
    }


def _bound_command_preview(content: str) -> tuple[str, dict[str, Any]]:
    """结构化命令 preview：保留 exit_code/success/artifact_id，字段内截断。

    返回 (preview, meta)，meta 键按 m2-contract.md §1.2 矩阵。
    """
    try:
        tree = json.loads(content)
    except Exception:
        # parsed 来自同一 content，正常不至此；退化为通用界（登记的兜底）。
        return _bound_generic_preview(content)
    located = locate_command_payload(tree)
    if located is None:
        return _bound_generic_preview(content)

    def _as_text(value: Any) -> str:
        if isinstance(value, str):
            return value
        return "" if value is None else str(value)

    stdout_raw = _as_text(located.get("stdout"))
    stderr_raw = _as_text(located.get("stderr"))
    wire_stdout = located.get("stdout_truncated") is True
    wire_stderr = located.get("stderr_truncated") is True
    artifact_raw = located.get("artifact_id", located.get("artifactId"))
    artifact_id = artifact_raw if isinstance(artifact_raw, str) and artifact_raw else None

    stdout_new, stdout_cut = _bound_command_field(stdout_raw, COMMAND_STDOUT_PREVIEW_CHARS)
    stderr_new, stderr_cut = _bound_command_field(stderr_raw, COMMAND_STDERR_PREVIEW_CHARS)
    if stdout_cut:
        located["stdout"] = stdout_new
    if stderr_cut:
        located["stderr"] = stderr_new

    wire_truncated = wire_stdout or wire_stderr or artifact_id is not None
    truncated = wire_truncated or stdout_cut or stderr_cut
    if not truncated:
        if len(content) <= RESULT_PREVIEW_LIMIT:
            # wire 侧未截断且字段未切 = preview 即完整结果：原文字节透传。
            return content, {"truncated": False, "sizeBytes": len(content.encode("utf-8"))}
        # Review P0-2：命令形载荷可由其他大键撑爆（read_file 读到含 exit_code
        # 的 JSON 即命中）——wire 未截断也必须过统一 4096 界（矩阵第 4 行）。
        return _bound_generic_preview(content)

    if stdout_cut or stderr_cut:
        preview = json.dumps(tree, ensure_ascii=False, separators=(",", ":"))
    else:
        preview = content
    # 病态兜底（其他大键/转义爆炸）：整体走通用截断（m2-contract.md §3）。
    if len(preview) > RESULT_PREVIEW_LIMIT:
        preview, generic_meta = _bound_generic_preview(preview)
        if artifact_id is not None:
            generic_meta["artifactRef"] = artifact_id
            generic_meta["status"] = "available"
        elif wire_truncated:
            generic_meta["errorCode"] = "artifact_unavailable"
        if wire_truncated:
            generic_meta.pop("sizeBytes", None)  # wire 截断过 → 完整大小未知
        else:
            generic_meta["sizeBytes"] = len(content.encode("utf-8"))
        return preview, generic_meta

    meta: dict[str, Any] = {"truncated": True}
    if artifact_id is not None:
        meta["artifactRef"] = artifact_id
        meta["status"] = "available"
    else:
        meta["status"] = "unavailable"
        if wire_truncated:
            # wire 截断过但 bundle 没落成（预算满/IO 失败/旧 runtime）。
            meta["errorCode"] = "artifact_unavailable"
    if not wire_truncated:
        # wire 未截断 = 我们看到的就是完整输出，字节数已知；反之未知 → 省略。
        meta["sizeBytes"] = len(content.encode("utf-8"))
    return preview, meta


def bound_tool_preview(content: str, parsed: tuple[str, str, int] | None) -> tuple[str, dict[str, Any]]:
    """T2.3 单入口：有界 preview + 元数据（截断/ref/大小/状态/错误码）。"""
    if parsed is not None:
        return _bound_command_preview(content)
    return _bound_generic_preview(content)
