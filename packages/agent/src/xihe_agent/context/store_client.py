"""HTTP client for the CP Context Service and Event Store."""

import uuid
from datetime import datetime
from typing import Any

import httpx

from xihe_agent.interfaces.event import Event
from xihe_agent.interfaces.event_store import EventStore


class CPContextServiceClient:
    """Client for fetching `AgentContext` snapshots from CP."""

    def __init__(self, base_url: str, api_token: str) -> None:
        self._base_url = base_url.rstrip("/")
        self._api_token = api_token
        # Internal CP only: never read env proxies (PLAN-0539) — `trust_env`
        # parses NO_PROXY entries and a malformed one aborts construction.
        self._client = httpx.AsyncClient(timeout=30.0, trust_env=False)

    def with_token(self, api_token: str) -> "CPContextServiceClient":
        """A view of this client that authenticates with `api_token` (task-1231).

        The process-level singleton keeps the instance credential for the channels that have no
        run subject (startup crash recovery); a chat run takes a per-run credential through this
        view, which shares the underlying connection pool. Nothing here falls back: a blank token
        is the caller's bug and fails closed at construction.
        """
        if not isinstance(api_token, str) or not api_token.strip():
            raise ValueError("run token is required for a run-scoped CP context client")
        clone = object.__new__(type(self))
        clone.__dict__.update(self.__dict__)
        clone._api_token = api_token
        return clone

    async def get_context_snapshot(
        self,
        session_id: str,
        after_sequence: int = 0,
        run_id: str | None = None,
        branch_id: str | None = None,
    ) -> dict[str, Any]:
        """Fetch the projected `AgentContext` snapshot for a session.

        PLAN-0410 T2.3: the branch selector rides as `runId` (CP derives the
        durable branch) and/or the CP-given `branchId`; CP validates both and
        fails closed (404/409) instead of degrading to the full Session.

        PLAN-0416 T2.4: `afterSequence` is a cursor/cache hint. CP always
        replays the full visible branch state, so a resumed read is
        recover-equivalent to a live one — it is never a read filter.
        """
        url = f"{self._base_url}/internal/v1/context/{session_id}/snapshot"
        params: dict[str, Any] = {"afterSequence": after_sequence}
        if run_id:
            params["runId"] = run_id
        if branch_id:
            params["branchId"] = branch_id
        response = await self._client.get(
            url,
            params=params,
            headers=self._headers(),
        )
        response.raise_for_status()
        return response.json()

    async def resolve_nested_agents(
        self,
        session_id: str,
        tool: str,
        path: str,
        root_id: str | None = None,
        run_id: str | None = None,
    ) -> dict[str, Any]:
        """PLAN-0627 M1 (D27-06): resolve the ancestor AGENTS.md chain for a path.

        CP owns the walk (workspace-root upper bound, root file excluded because
        the eager L1 source already carries it, per-file read policy), so the
        Agent never reads the workspace itself and never bypasses CP policy.
        """
        url = f"{self._base_url}/internal/v1/context/{session_id}/agents-md/resolve"
        payload: dict[str, str] = {"tool": tool, "path": path}
        if root_id:
            payload["rootId"] = root_id
        if run_id:
            payload["runId"] = run_id
        response = await self._client.post(
            url,
            json=payload,
            headers=self._headers(),
        )
        response.raise_for_status()
        return response.json()

    def _headers(self) -> dict[str, str]:
        return {
            "Accept": "application/json",
            "Authorization": f"Bearer {self._api_token}",
        }


class CPEventStoreClient(EventStore):
    """Client that appends domain events to the CP Event Store."""

    def __init__(self, base_url: str, api_token: str) -> None:
        self._base_url = base_url.rstrip("/")
        self._api_token = api_token
        # Internal CP only: never read env proxies (PLAN-0539).
        self._client = httpx.AsyncClient(timeout=30.0, trust_env=False)

    def with_token(self, api_token: str) -> "CPEventStoreClient":
        """Per-run view; see `CPContextServiceClient.with_token` (task-1231)."""
        if not isinstance(api_token, str) or not api_token.strip():
            raise ValueError("run token is required for a run-scoped CP event store client")
        clone = object.__new__(type(self))
        clone.__dict__.update(self.__dict__)
        clone._api_token = api_token
        return clone

    async def append(self, event: Event) -> Event:
        url = f"{self._base_url}/internal/v1/context/{event.aggregate_id}/events"
        payload = self._event_to_dict(event)
        response = await self._client.post(
            url,
            json=payload,
            headers=self._headers(),
        )
        response.raise_for_status()
        data = response.json()
        return event.with_sequence(data["sequence"])

    async def append_many(self, aggregate_id: str, events: list[Event]) -> list[Event]:
        url = f"{self._base_url}/internal/v1/context/{aggregate_id}/events/batch"
        payload = [self._event_to_dict(e) for e in events]
        response = await self._client.post(
            url,
            json=payload,
            headers=self._headers(),
        )
        response.raise_for_status()
        data = response.json()
        sequences = data["sequences"]
        return [e.with_sequence(seq) for e, seq in zip(events, sequences)]

    async def read(self, aggregate_id: str, after_sequence: int = 0):
        url = f"{self._base_url}/internal/v1/context/{aggregate_id}/events"
        params = {"afterSequence": after_sequence}
        response = await self._client.get(
            url,
            params=params,
            headers=self._headers(),
        )
        response.raise_for_status()
        for raw in response.json():
            yield self._event_from_dict(raw)

    async def get_latest_sequence(self, aggregate_id: str) -> int:
        url = f"{self._base_url}/internal/v1/context/{aggregate_id}/events/latest"
        response = await self._client.get(url, headers=self._headers())
        response.raise_for_status()
        return response.json()["sequence"]

    async def fork(
        self,
        source_aggregate_id: str,
        at_sequence: int,
        new_aggregate_id: str,
    ) -> int:
        url = f"{self._base_url}/internal/v1/context/{source_aggregate_id}/fork"
        payload = {
            "atSequence": at_sequence,
            "newAggregateId": new_aggregate_id,
        }
        response = await self._client.post(url, json=payload, headers=self._headers())
        response.raise_for_status()
        return response.json()["sequence"]

    def _headers(self) -> dict[str, str]:
        return {
            "Accept": "application/json",
            "Content-Type": "application/json",
            "Authorization": f"Bearer {self._api_token}",
        }

    def _event_to_dict(self, event: Event) -> dict[str, Any]:
        return {
            "event_id": event.event_id,
            "aggregate_id": event.aggregate_id,
            "sequence": event.sequence,
            "type": event.type,
            "payload": event.payload,
            "created_at": event.created_at.isoformat(),
            "correlation_id": event.correlation_id,
            "causation_id": event.causation_id,
        }

    def _event_from_dict(self, raw: dict[str, Any]) -> Event:
        created_at_raw = raw["created_at"]
        if isinstance(created_at_raw, str):
            created_at = datetime.fromisoformat(created_at_raw)
        else:
            created_at = created_at_raw
        return Event(
            aggregate_id=raw["aggregate_id"],
            sequence=raw["sequence"],
            type=raw["type"],
            payload=raw["payload"],
            created_at=created_at,
            correlation_id=raw.get("correlation_id"),
            causation_id=raw.get("causation_id"),
            # The frozen CP read contract carries no event_id; read-derived
            # events are never re-appended, so a fresh identity is safe here.
            event_id=raw.get("event_id") or str(uuid.uuid4()),
        )
