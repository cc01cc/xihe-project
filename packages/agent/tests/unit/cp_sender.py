"""Test adapter that sends fixture traffic through an explicit CP dispatch target."""

from __future__ import annotations

from typing import Any

from run_lease_support import make_run_lease

from xihe_agent.adapters.api_chat_model import ApiChatModel as ProductionApiChatModel
from xihe_agent.llm.api_sender import ApiSender as ProductionApiSender
from xihe_agent.llm.api_sender import CpDispatch


class CpSender(ProductionApiSender):
    """Production sender plus an explicit local CP dispatch identity for fixtures."""

    def __init__(
        self,
        api_type,
        grant: dict[str, Any],
        request_id: str,
        timeout: float,
        **kwargs: Any,
    ) -> None:
        dispatch = kwargs.pop("dispatch", None)
        if dispatch is None:
            dispatch = CpDispatch(
                cp_url=str(grant.get("baseUrl") or ""),
                run_lease=make_run_lease(
                    run_id="fixture-run-id",
                    session_id="fixture-session",
                    workspace_id=None,
                ),
                run_id="fixture-run-id",
            )
        super().__init__(api_type, grant, request_id, timeout, dispatch=dispatch, **kwargs)


class CpChatModel(ProductionApiChatModel):
    """Chat model fixture that always supplies an explicit local CP dispatch identity."""

    def __init__(self, *, grant: dict[str, Any], **kwargs: Any) -> None:
        if not kwargs.get("cp_url"):
            kwargs["cp_url"] = str(grant.get("baseUrl") or "")
        if not kwargs.get("run_lease"):
            kwargs["run_lease"] = make_run_lease(
                run_id="fixture-run-id",
                session_id="fixture-session",
                workspace_id=None,
            )
        if not kwargs.get("run_id"):
            kwargs["run_id"] = "fixture-run-id"
        super().__init__(grant=grant, **kwargs)
