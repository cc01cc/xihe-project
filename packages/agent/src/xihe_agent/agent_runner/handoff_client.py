"""Transport for the two hand-off faces (see :mod:`xihe_agent.adapters.handoff_tools`).

Two CP internal calls, both run-scoped (the run in the path IS the actor — session, workspace, owner
and responder principal all come off the chat_runs row):

* ``GET  /internal/v1/chat/runs/{runId}/participants`` — the roster the model may read names from;
* ``POST /internal/v1/chat/runs/{runId}/to`` — TO by display name.

Deliberate details:

* ``trust_env=False``: an internal CP hop must never read env proxies, where a malformed
  ``NO_PROXY`` once aborted client construction.
* A name the roster does not know comes back as a 422 whose detail carries
  ``reason=mention_unresolved``. That is the platform's existing word for "this name resolved to
  nobody" and this client passes it through instead of inventing its own vocabulary.
* The idempotency key is derived from (runId, target, instruction): retrying the SAME call is a
  replay, changing the target or the text is a new submission — the same rule the composer
  applies, where changing the audience is a new submission.

Gray release: no ``XIHE_CP_URL`` ⇒ the builder returns ``None`` and the tools answer
``HANDOFF_CLIENT_UNAVAILABLE``; a run without ``runId`` is equally un-wired (this face is run-scoped by
construction, so there is no meaningful fallback).
"""

from __future__ import annotations

import hashlib
import os
from collections.abc import Mapping
from typing import Any

import httpx
from loguru import logger

from xihe_agent.adapters.handoff_tools import (
    TOOL_DISPATCH,
    TOOL_LIST_PARTICIPANTS,
)
from xihe_agent.run_lease import lease_headers, require_context_lease

CODE_INPUT_REQUIRED = "HANDOFF_INPUT_REQUIRED"
CODE_TRANSPORT = "HANDOFF_TRANSPORT_ERROR"
CODE_PROTOCOL = "HANDOFF_PROTOCOL_ERROR"


class HandoffClientError(RuntimeError):
    """A CP refusal (or a client-side protocol violation) carrying a code."""

    def __init__(self, code: str, detail: str) -> None:
        super().__init__(f"{code}: {detail}")
        self.code = code
        self.detail = detail


def resolve_cp_base_url(environ: Mapping[str, str] | None = None) -> str | None:
    """The gray-release gate: wired only when CP is explicitly configured."""
    env = os.environ if environ is None else environ
    raw = (env.get("XIHE_CP_URL") or "").strip()
    if not raw:
        return None
    return raw.rstrip("/")


def _idempotency_key(run_id: str, target: str, instruction: str) -> str:
    digest = hashlib.sha256(f"{target}\n{instruction}".encode()).hexdigest()[:16]
    return f"{run_id}:to:{digest}"


def _problem(resp: httpx.Response) -> tuple[str, str]:
    """(code, detail) from an RFC 9457 body, without leaking anything else."""
    try:
        body = resp.json()
    except Exception:
        return f"HANDOFF_HTTP_{resp.status_code}", ""
    if not isinstance(body, Mapping):
        return f"HANDOFF_HTTP_{resp.status_code}", ""
    code = body.get("code")
    detail = body.get("detail")
    return (
        code if isinstance(code, str) and code else f"HANDOFF_HTTP_{resp.status_code}",
        detail if isinstance(detail, str) else "",
    )


def build_handoff_client(
    context: Any,
    *,
    environ: Mapping[str, str] | None = None,
) -> Any | None:
    """Build the run-scoped callable, or ``None`` to stay un-wired."""
    base = resolve_cp_base_url(environ)
    if base is None:
        return None
    metadata = getattr(context, "metadata", None)
    if not isinstance(metadata, Mapping):
        return None
    raw_run = metadata.get("runId")
    if not raw_run:
        return None
    run_id = str(raw_run)
    lease = require_context_lease(context, run_id=run_id)
    # Wiring must be observable: the first question after a failed hand-off is
    # whether the face reached the tool table and which CP it points at. The log
    # also settles which ``XIHE_CP_URL`` won between the stack-derived env and the
    # value pinned in ``.env.dev``.
    logger.info(
        "[LIFECYCLE] service=agent event=handoff_client_wired cpOrigin={} runId={} tokenSet={}",
        base,
        run_id,
        bool(lease.token),
    )

    async def client(tool: str, arguments: dict[str, Any]) -> dict[str, Any]:
        headers = lease_headers(lease)
        run_url = f"{base}/internal/v1/chat/runs/{run_id}"
        try:
            async with httpx.AsyncClient(trust_env=False, timeout=30) as http:
                if tool == TOOL_LIST_PARTICIPANTS:
                    resp = await http.get(f"{run_url}/participants", headers=headers)
                    if resp.status_code != 200:
                        code, detail = _problem(resp)
                        raise HandoffClientError(code, detail)
                    body = resp.json()
                    peers = body.get("participants") if isinstance(body, Mapping) else None
                    if not isinstance(peers, list):
                        raise HandoffClientError(CODE_PROTOCOL, "participants is not an array")
                    return {
                        "status": "ok",
                        "participants": [
                            {
                                "display_name": peer.get("displayName"),
                                "kind": peer.get("principalKind"),
                                "role": peer.get("role"),
                                "disabled": bool(peer.get("disabled")),
                                "default_to": "to" in (peer.get("deliveryDefaults") or []),
                            }
                            for peer in peers
                            if isinstance(peer, Mapping)
                        ],
                        "default_to": [
                            peer.get("displayName")
                            for peer in peers
                            if isinstance(peer, Mapping) and "to" in (peer.get("deliveryDefaults") or [])
                        ],
                    }

                if tool == TOOL_DISPATCH:
                    target = str(arguments.get("target_display_name") or "").strip()
                    instruction = str(arguments.get("instruction") or "").strip()
                    if not target or not instruction:
                        raise HandoffClientError(
                            CODE_INPUT_REQUIRED,
                            "target_display_name and instruction are both required",
                        )
                    resp = await http.post(
                        f"{run_url}/to",
                        headers={**headers, "Idempotency-Key": _idempotency_key(run_id, target, instruction)},
                        json={
                            "content": instruction,
                            "toDisplayNames": [target],
                            "ccDisplayNames": [],
                        },
                    )
                    if resp.status_code == 200:
                        return _dispatch_success(target, resp.json())
                    code, detail = _problem(resp)
                    # An unknown name is a retryable user error, not a transport failure: hand the
                    # platform's own word and a hint back to the model.
                    if "mention_unresolved" in detail:
                        return {
                            "status": "refused",
                            "reason": "mention_unresolved",
                            "target": target,
                            "detail": detail,
                            "hint": (
                                "That display name resolved to nobody in this conversation. "
                                f"Call {TOOL_LIST_PARTICIPANTS} and use a name from that list; "
                                "do not guess."
                            ),
                        }
                    raise HandoffClientError(code, detail)

                raise HandoffClientError(CODE_PROTOCOL, f"unknown hand-off tool: {tool}")
        except HandoffClientError:
            raise
        except Exception as exc:  # transport: reported, never silently swallowed
            logger.warning(
                "[LIFECYCLE] service=agent event=handoff_transport_error tool={} errorType={}",
                tool,
                type(exc).__name__,
            )
            raise HandoffClientError(CODE_TRANSPORT, type(exc).__name__) from None

    return client


def _dispatch_success(target: str, body: Any) -> dict[str, Any]:
    """A legible success: what happened to the one target, and whether a line was announced."""
    to = body.get("to") if isinstance(body, Mapping) else None
    run_ids = to.get("runIds") if isinstance(to, Mapping) else None
    dispatched = len(run_ids) if isinstance(run_ids, list) else 0
    already_targeted = to.get("alreadyTargeted") if isinstance(to, Mapping) else None
    already = len(already_targeted) if isinstance(already_targeted, list) else 0
    announced = isinstance(body, Mapping) and body.get("messageId") is not None
    if dispatched:
        status = "ok"
        text = (
            f"{target} was woken: their agent now owns a run of its own and will answer in this "
            "conversation. You do not need to wait for it."
        )
    elif already:
        # "already_targeted" is a delivered fact, not a missing run: the platform fanned this
        # submission's TO out before the calling run started, so "not started" would contradict a
        # run the human can already see.
        status = "already_targeted"
        text = (
            f"The platform already delivered this message to {target}; they do not need a second "
            "dispatch. Their run is already underway — do not claim it is missing."
        )
    else:
        status = "not_dispatched"
        text = (
            f"{target} was named but no run was started (muted, judged no, refused or failed). "
            "The platform recorded why; do not retry blindly."
        )
    return {
        "status": status,
        "target": target,
        "dispatched_runs": dispatched,
        "alreadyTargeted": already > 0,
        "announced": announced,
        "message": text,
    }
