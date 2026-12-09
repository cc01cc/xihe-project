"""
E2E test: UI dev proxy forwards requests to the control plane.
Precondition: the host integration runner starts CP/Agent/Runtime/UI
(`mise run test:integration` or `mise run dev:host`); Compose is not a prerequisite.
"""

import os
import json
import tempfile
import uuid
from pathlib import Path

import httpx


os.environ.pop("HTTP_PROXY", None)
os.environ.pop("HTTPS_PROXY", None)
os.environ.pop("http_proxy", None)
os.environ.pop("https_proxy", None)
os.environ.pop("ALL_PROXY", None)
os.environ.pop("all_proxy", None)


_WORKSPACE = None


def _workspace_root():
    global _WORKSPACE
    if _WORKSPACE is None:
        _WORKSPACE = tempfile.mkdtemp(prefix="xihe-ui-proxy-ws-")
    return _WORKSPACE


def _iter_sse_events(lines):
    event_name = "message"
    data_lines: list[str] = []

    for line in lines:
        if line == "":
            if data_lines:
                yield event_name, "\n".join(data_lines)
            event_name = "message"
            data_lines = []
            continue

        if line.startswith("event:"):
            event_name = line.split(":", 1)[1].strip()
            continue

        if line.startswith("data:"):
            data_lines.append(line.split(":", 1)[1].strip())


def _wait_for_connected_event(events):
    for event_name, raw_payload in events:
        if event_name == "connected":
            return raw_payload
    raise AssertionError("SSE stream ended before connected event")


def _collect_stream_text(events) -> str:
    chunks: list[str] = []

    for event_name, raw_payload in events:
        payload = json.loads(raw_payload)

        if event_name == "token":
            chunks.append(payload.get("content", ""))
            continue

        if event_name == "error":
            raise AssertionError(payload.get("error", "Unknown SSE error"))

        if event_name == "done":
            return "".join(chunks)

    raise AssertionError("SSE stream ended before done event")


def _workspace_headers(base_url: str, auth: dict, host_path: str) -> dict[str, str]:
    """Auth may return workspaceId=null; create a direct_attach workspace explicitly."""
    headers = {"Authorization": f"Bearer {auth['accessToken']}"}
    if auth.get("workspaceId"):
        return {**headers, "X-Workspace-Id": auth["workspaceId"]}
    Path(host_path, "src").mkdir(parents=True, exist_ok=True)
    Path(host_path, "test.txt").write_text("Hello from xihe workspace\n", encoding="utf-8")
    response = httpx.post(
        f"{base_url}/api/v1/workspaces",
        json={
            "name": f"ui-proxy-{uuid.uuid4().hex[:12]}",
            "storageMode": "direct_attach",
            "executionMode": "windows-host",
            "acknowledgeNoIsolation": True,
            "roots": [{"path": host_path}],
        },
        headers=headers,
        timeout=15,
        trust_env=False,
    )
    assert response.status_code == 201, response.text
    return {**headers, "X-Workspace-Id": response.json()["id"]}


def _create_session(base_url: str) -> tuple[str, dict[str, str]]:
    host_path = _workspace_root()
    registration = httpx.post(
        f"{base_url}/api/v1/auth/register",
        json={
            "email": f"ui-proxy-{os.getpid()}@test.com",
            "password": "Pass1234!",
            "name": "UI Proxy",
        },
        timeout=10,
        trust_env=False,
    )
    assert registration.status_code == 201, registration.text
    auth = registration.json()
    headers = _workspace_headers(base_url, auth, host_path)
    session = httpx.post(
        f"{base_url}/api/v1/sessions",
        json={"title": "UI Proxy"},
        headers=headers,
        timeout=10,
        trust_env=False,
    )
    assert session.status_code == 201, session.text
    return session.json()["id"], headers


def _root_branch_id(base_url: str, session_id: str, headers: dict[str, str]) -> str:
    response = httpx.get(
        f"{base_url}/api/v1/sessions/{session_id}/branches",
        headers=headers,
        timeout=10,
        trust_env=False,
    )
    assert response.status_code == 200, response.text
    return response.json()["items"][0]["branchId"]


def test_ui_dev_proxy_stream(ui_stack):
    """Vite dev proxy should stream CP responses through /api."""
    session_id, headers = _create_session(ui_stack["ui_url"])
    branch_id = _root_branch_id(ui_stack["ui_url"], session_id, headers)
    events_url = f"{ui_stack['ui_url']}/api/v1/events?sessionId={session_id}"

    with httpx.stream("GET", events_url, headers=headers, timeout=30, trust_env=False) as events_response:
        assert events_response.status_code == 200
        assert "text/event-stream" in events_response.headers.get("content-type", "")
        events = _iter_sse_events(events_response.iter_lines())
        _wait_for_connected_event(events)

        chat_response = httpx.post(
            f"{ui_stack['ui_url']}/api/v1/chat",
            json={
                "sessionId": session_id,
                "branchId": branch_id,
                "content": "读取 test.txt",
                "stream": True,
                "toolMode": "workspace",
            },
            headers=headers,
            timeout=30,
            trust_env=False,
        )
        assert chat_response.status_code == 202
        assert chat_response.json()["status"] == "accepted"

        streamed_text = _collect_stream_text(events)
        assert "Hello from xihe workspace" in streamed_text
