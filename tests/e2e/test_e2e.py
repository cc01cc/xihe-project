"""
E2E test: Full chain UI → CP → Agent → CP → Runtime
Simulates user interaction by calling CP endpoints directly.
"""
import json
import os
import tempfile
import uuid
from pathlib import Path

# Disable proxy for local connections.
os.environ.pop("HTTP_PROXY", None)
os.environ.pop("HTTPS_PROXY", None)
os.environ.pop("http_proxy", None)
os.environ.pop("https_proxy", None)
os.environ.pop("ALL_PROXY", None)
os.environ.pop("all_proxy", None)

import httpx


_WORKSPACE = None


def _workspace_root():
    """One temp root per e2e run; `ui_stack` reuses the backend_stack fixture."""
    global _WORKSPACE
    if _WORKSPACE is None:
        _WORKSPACE = tempfile.mkdtemp(prefix="xihe-e2e-ws-")
    return _WORKSPACE


def _test_workspace_root():
    """A directory with the fixture file the tool-call test asks to read."""
    root = tempfile.mkdtemp(prefix="xihe-e2e-tool-")
    Path(root, "src").mkdir(parents=True, exist_ok=True)
    Path(root, "test.txt").write_text("Hello from xihe workspace\n", encoding="utf-8")
    return root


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
            "name": f"e2e-{uuid.uuid4().hex[:12]}",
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


def _tool_workspace_headers(base_url: str, auth: dict) -> dict[str, str]:
    """The tool-call test needs its own root: it asserts on `test.txt`."""
    return _workspace_headers(base_url, auth, _test_workspace_root())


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
        if event_name != "connected":
            continue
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


def _create_session(
    base_url: str,
    name: str,
    tool_workspace: bool = False,
) -> tuple[str, dict[str, str]]:
    host_path = _workspace_root()
    email = f"{name}-{os.getpid()}@test.com"
    registration = httpx.post(
        f"{base_url}/api/v1/auth/register",
        json={"email": email, "password": "Pass1234!", "name": name},
        timeout=10,
        trust_env=False,
    )
    assert registration.status_code == 201, registration.text
    auth = registration.json()
    headers = (
        _tool_workspace_headers(base_url, auth)
        if tool_workspace and not auth.get("workspaceId")
        else _workspace_headers(base_url, auth, host_path)
    )
    session = httpx.post(
        f"{base_url}/api/v1/sessions",
        json={"title": name},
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


def test_e2e_chat(backend_stack):
    """User sends message → Agent replies via CP → UI receives SSE."""
    session_id, headers = _create_session(backend_stack["cp_url"], "e2e-chat")
    branch_id = _root_branch_id(backend_stack["cp_url"], session_id, headers)
    events_url = f"{backend_stack['cp_url']}/api/v1/events?sessionId={session_id}"

    with httpx.stream("GET", events_url, headers=headers, timeout=30, trust_env=False) as events_response:
        assert events_response.status_code == 200
        events = _iter_sse_events(events_response.iter_lines())
        _wait_for_connected_event(events)

        chat_response = httpx.post(
            f"{backend_stack['cp_url']}/api/v1/chat",
            json={"sessionId": session_id, "branchId": branch_id, "content": "你好", "stream": True, "toolMode": "none"},
            headers=headers,
            timeout=30,
            trust_env=False,
        )
        assert chat_response.status_code == 202
        assert chat_response.json()["status"] == "accepted"

        streamed_text = _collect_stream_text(events)
        assert streamed_text
        assert "你好" in streamed_text or "xihe Agent" in streamed_text


def test_e2e_tool_call(backend_stack):
    """User asks to read file → Agent calls tool → returns file content."""
    session_id, headers = _create_session(
        backend_stack["cp_url"], "e2e-tool", tool_workspace=True
    )
    branch_id = _root_branch_id(backend_stack["cp_url"], session_id, headers)
    events_url = f"{backend_stack['cp_url']}/api/v1/events?sessionId={session_id}"

    with httpx.stream("GET", events_url, headers=headers, timeout=30, trust_env=False) as events_response:
        assert events_response.status_code == 200
        events = _iter_sse_events(events_response.iter_lines())
        _wait_for_connected_event(events)

        chat_response = httpx.post(
            f"{backend_stack['cp_url']}/api/v1/chat",
            json={"sessionId": session_id, "branchId": branch_id, "content": "读取 test.txt", "stream": True, "toolMode": "workspace"},
            headers=headers,
            timeout=30,
            trust_env=False,
        )
        assert chat_response.status_code == 202
        assert chat_response.json()["status"] == "accepted"

        streamed_text = _collect_stream_text(events)
        assert "Hello from xihe workspace" in streamed_text


def test_e2e_health(backend_stack):
    """All services should be healthy."""
    _, headers = _create_session(backend_stack["cp_url"], "e2e-health")
    response = httpx.get(f"{backend_stack['cp_url']}/api/v1/health", timeout=5, trust_env=False)
    assert response.json()["status"] == "UP"

    response = httpx.get(f"{backend_stack['agent_url']}/internal/v1/agent/health", timeout=5, trust_env=False)
    assert response.json()["liveness"] == "up"

    response = httpx.post(
        f"{backend_stack['cp_url']}/api/v1/mcp",
        json={
            "jsonrpc": "2.0",
            "method": "initialize",
            "params": {
                "protocolVersion": "2024-11-05",
                "capabilities": {},
                "clientInfo": {"name": "health-check", "version": "0.1.0"},
            },
            "id": 1,
        },
        headers={**headers, "Content-Type": "application/json", "Accept": "application/json, text/event-stream"},
        timeout=10,
        trust_env=False,
    )
    assert response.status_code == 200
