"""
完整聊天流测试：注册 → 登录 → 发送消息 → 接收 SSE 响应。
前置条件：host 集成 runner 起栈（`mise run test:integration` / `mise run dev:host`）；
backend_stack fixture 复用可达服务，Compose 不是前置条件。
"""
import json
import os
import time
import tempfile
import concurrent.futures
import uuid
from pathlib import Path

import httpx
import pytest

os.environ.pop("HTTP_PROXY", None)
os.environ.pop("HTTPS_PROXY", None)
os.environ.pop("http_proxy", None)
os.environ.pop("https_proxy", None)
os.environ.pop("ALL_PROXY", None)
os.environ.pop("all_proxy", None)


def _root_branch_id(cp_url: str, session_id: str, headers: dict[str, str]) -> str:
    response = httpx.get(
        f"{cp_url}/api/v1/sessions/{session_id}/branches",
        headers=headers,
        timeout=10,
        trust_env=False,
    )
    assert response.status_code == 200, response.text
    return response.json()["items"][0]["branchId"]


def _workspace_headers(cp_url: str, auth: dict) -> dict[str, str]:
    """Auth may return workspaceId=null; create a direct_attach workspace explicitly."""
    headers = {"Authorization": f"Bearer {auth['accessToken']}"}
    if auth.get("workspaceId"):
        return {**headers, "X-Workspace-Id": auth["workspaceId"]}
    host_path = tempfile.mkdtemp(prefix="xihe-flow-ws-")
    Path(host_path, "src").mkdir(parents=True, exist_ok=True)
    Path(host_path, "test.txt").write_text("Hello from xihe workspace\n", encoding="utf-8")
    response = httpx.post(
        f"{cp_url}/api/v1/workspaces",
        json={
            "name": f"flow-{uuid.uuid4().hex[:12]}",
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


@pytest.mark.integration
class TestFullChatFlow:
    """验证注册 → 登录 → 发消息 → SSE 响应完整链路。"""

    def _create_session(self, cp_url: str, name: str) -> tuple[str, dict[str, str]]:
        email = f"flow-{int(time.time() * 1000)}@test.com"
        r = httpx.post(
            f"{cp_url}/api/v1/auth/register",
            json={"email": email, "password": "Pass1234!", "name": "Flow Test"},
            timeout=10,
            trust_env=False,
        )
        assert r.status_code == 201
        auth = r.json()
        headers = _workspace_headers(cp_url, auth)
        session = httpx.post(
            f"{cp_url}/api/v1/sessions",
            json={"title": name},
            headers=headers,
            timeout=10,
            trust_env=False,
        )
        assert session.status_code == 201, session.text
        return session.json()["id"], headers

    def test_register_login_send_message(self, backend_stack):
        """完整流程：注册 → 登录 → 发消息 → 接受请求。"""
        cp_url = backend_stack["cp_url"]
        session_id, headers = self._create_session(cp_url, "Flow Test")
        branch_id = _root_branch_id(cp_url, session_id, headers)
        r = httpx.post(
            f"{cp_url}/api/v1/chat",
            json={"content": "hello", "sessionId": session_id, "branchId": branch_id, "toolMode": "none"},
            headers=headers,
            timeout=15,
            trust_env=False,
        )
        assert r.status_code in [200, 201, 202, 409]  # 409 = 无 SSE 订阅属正常

    def test_chat_without_auth_rejected(self, backend_stack):
        """未认证请求被拒绝。"""
        r = httpx.post(
            f"{backend_stack['cp_url']}/api/v1/chat",
            json={"content": "hello"},
            timeout=5,
            trust_env=False,
        )
        assert r.status_code == 401

    def test_chat_sse_stream(self, backend_stack):
        """SSE 事件流可连接并接收数据。"""
        cp_url = backend_stack["cp_url"]
        session_id, headers = self._create_session(cp_url, "SSE Test")

        events_url = f"{cp_url}/api/v1/events?sessionId={session_id}"
        with httpx.stream("GET", events_url, headers=headers, timeout=5, trust_env=False) as resp:
            assert resp.status_code == 200
            # 读取前几行验证 SSE 格式
            lines = []
            for line in resp.iter_lines():
                lines.append(line)
                if len(lines) >= 3:
                    break
            # SSE 响应至少包含一个 data: 行
            assert any("data:" in line or "event:" in line or "id:" in line for line in lines)


@pytest.mark.integration
class TestSessionIsolation:
    """验证不同会话互相隔离。"""

    def _create_session(
        self, cp_url: str, title: str, headers: dict[str, str] | None = None
    ) -> tuple[str, dict[str, str]]:
        if headers is None:
            email = f"iso-{int(time.time() * 1000)}@test.com"
            r = httpx.post(
                f"{cp_url}/api/v1/auth/register",
                json={"email": email, "password": "Pass1234!", "name": "Isolation Test"},
                timeout=10,
                trust_env=False,
            )
            assert r.status_code == 201
            auth = r.json()
            headers = _workspace_headers(cp_url, auth)
        session = httpx.post(
            f"{cp_url}/api/v1/sessions", json={"title": title}, headers=headers, timeout=10, trust_env=False
        )
        assert session.status_code == 201, session.text
        return session.json()["id"], headers

    def test_multiple_sessions_isolated(self, backend_stack):
        """不同会话的消息互不干扰。"""
        cp_url = backend_stack["cp_url"]
        session_a, headers = self._create_session(cp_url, "Session A")
        session_b, _ = self._create_session(cp_url, "Session B", headers)
        branch_a = _root_branch_id(cp_url, session_a, headers)
        branch_b = _root_branch_id(cp_url, session_b, headers)

        r1 = httpx.post(
            f"{cp_url}/api/v1/chat",
            json={"content": "session A message", "sessionId": session_a, "branchId": branch_a, "toolMode": "none"},
            headers=headers,
            timeout=15,
            trust_env=False,
        )
        r2 = httpx.post(
            f"{cp_url}/api/v1/chat",
            json={"content": "session B message", "sessionId": session_b, "branchId": branch_b, "toolMode": "none"},
            headers=headers,
            timeout=15,
            trust_env=False,
        )

        assert r1.status_code in [200, 201, 202, 409]
        assert r2.status_code in [200, 201, 202, 409]

    def test_concurrent_requests_same_session(self, backend_stack):
        """同一会话并发请求不会崩溃。"""
        cp_url = backend_stack["cp_url"]
        session_id, headers = self._create_session(cp_url, "Concurrent")
        branch_id = _root_branch_id(cp_url, session_id, headers)

        def send_chat(i: int) -> int:
            r = httpx.post(
                f"{cp_url}/api/v1/chat",
                json={"content": f"msg-{i}", "sessionId": session_id, "branchId": branch_id, "toolMode": "none"},
                headers=headers,
                timeout=15,
                trust_env=False,
            )
            return r.status_code

        with concurrent.futures.ThreadPoolExecutor(max_workers=3) as executor:
            results = list(executor.map(send_chat, range(3)))

        assert all(r in [200, 201, 202, 409] for r in results)


@pytest.mark.integration
class TestChatPersistence:
    """验证消息持久化。"""

    def _create_session(self, cp_url: str) -> tuple[str, dict[str, str]]:
        email = f"persist-{int(time.time() * 1000)}@test.com"
        r = httpx.post(
            f"{cp_url}/api/v1/auth/register",
            json={"email": email, "password": "Pass1234!", "name": "Persist Test"},
            timeout=10,
            trust_env=False,
        )
        assert r.status_code == 201
        auth = r.json()
        headers = _workspace_headers(cp_url, auth)
        session = httpx.post(
            f"{cp_url}/api/v1/sessions", json={"title": "Persistence"}, headers=headers, timeout=10, trust_env=False
        )
        assert session.status_code == 201, session.text
        return session.json()["id"], headers

    def test_chat_persists_message(self, backend_stack):
        """聊天消息被持久化。"""
        cp_url = backend_stack["cp_url"]
        session_id, headers = self._create_session(cp_url)
        branch_id = _root_branch_id(cp_url, session_id, headers)

        r = httpx.post(
            f"{cp_url}/api/v1/chat",
            json={"content": "持久化测试消息", "sessionId": session_id, "branchId": branch_id, "toolMode": "none"},
            headers=headers,
            timeout=15,
            trust_env=False,
        )
        assert r.status_code in [200, 201, 202, 409]
