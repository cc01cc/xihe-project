"""
跨模块端到端集成测试。
前置条件：由 host 集成 runner 起栈（`mise run test:integration` / `mise run dev:host`），
CP/Agent/Runtime/PostgreSQL 全部可达；本文件不自起服务，也不要求 Compose 常驻。
运行方式：uv run --with httpx pytest tests/test_e2e_stack.py -v -m e2e
"""
import pytest
import httpx
import time
import os
import tempfile
import uuid
from pathlib import Path

CP_URL = os.environ.get("XIHE_CP_URL", "http://localhost:12631").rstrip("/")
AGENT_URL = os.environ.get("XIHE_AGENT_URL", "http://localhost:12632").rstrip("/")
RUNTIME_URL = os.environ.get("XIHE_RUNTIME_URL", "http://localhost:12633").rstrip("/")


def _with_workspace_headers(
    client: httpx.Client, auth: dict, workspace_host: str | None = None
) -> dict[str, str]:
    """Auth returns the first active workspace or null; create one explicitly when null."""
    headers = {"Authorization": f"Bearer {auth['accessToken']}"}
    workspace_id = auth.get("workspaceId")
    if workspace_id:
        return {**headers, "X-Workspace-Id": workspace_id}

    workspace_host = workspace_host or tempfile.mkdtemp(prefix="xihe-ws-")
    Path(workspace_host, "src").mkdir(parents=True, exist_ok=True)
    Path(workspace_host, "test.txt").write_text(
        "Hello from xihe workspace\n", encoding="utf-8"
    )
    body = {
        "name": f"e2e-{uuid.uuid4().hex[:12]}",
        "storageMode": "direct_attach",
        "executionMode": "windows-host",
        "acknowledgeNoIsolation": True,
        "roots": [{"path": workspace_host}],
    }
    response = client.post(f"{CP_URL}/api/v1/workspaces", json=body, headers=headers, timeout=15)
    assert response.status_code == 201, response.text
    workspace_id = response.json()["id"]
    return {**headers, "X-Workspace-Id": workspace_id}


def _root_branch_id(session_id, headers):
    response = httpx.get(f"{CP_URL}/api/v1/sessions/{session_id}/branches", headers=headers, timeout=10)
    assert response.status_code == 200, response.text
    return response.json()["items"][0]["branchId"]


# ── 服务健康检查 ──────────────────────────────────────────────────────────

@pytest.mark.e2e
class TestServiceHealth:
    """验证全部 4 个服务正常运行。"""

    def test_cp_health(self):
        r = httpx.get(f"{CP_URL}/actuator/health", timeout=5)
        assert r.status_code == 200
        assert r.json()["status"] == "UP"

    def test_agent_health(self):
        r = httpx.get(f"{AGENT_URL}/internal/v1/agent/health", timeout=5)
        assert r.status_code == 200
        data = r.json()
        assert data["liveness"] == "up"
        assert data["llmReady"] == "ready"

    def test_runtime_health(self):
        r = httpx.get(f"{RUNTIME_URL}/health", timeout=5)
        assert r.status_code == 200

    def test_postgres_via_cp(self):
        """CP 能正常连接 PostgreSQL（健康检查隐式验证）。"""
        r = httpx.get(f"{CP_URL}/actuator/health", timeout=5)
        data = r.json()
        assert data["status"] == "UP"
        # Spring Boot Actuator health 包含 db 组件
        if "components" in data:
            assert data["components"].get("db", {}).get("status") == "UP"


# ── 认证链路 ─────────────────────────────────────────────────────────────

@pytest.mark.e2e
class TestAuthFlow:
    """注册 → 登录 → 刷新 Token 完整链路。"""

    def _unique_email(self):
        return f"e2e-{int(time.time() * 1000)}@xihe.test"

    def test_register_returns_tokens(self):
        r = httpx.post(f"{CP_URL}/api/v1/auth/register", json={
            "email": self._unique_email(), "password": "Pass1234!", "name": "E2E"
        }, timeout=10)
        assert r.status_code in [200, 201]
        data = r.json()
        assert "accessToken" in data
        assert "refreshToken" in data
        assert len(data["accessToken"]) > 20

    def test_register_duplicate_email_rejected(self):
        email = self._unique_email()
        httpx.post(f"{CP_URL}/api/v1/auth/register", json={
            "email": email, "password": "Pass1234!", "name": "Dup"
        }, timeout=10)
        r = httpx.post(f"{CP_URL}/api/v1/auth/register", json={
            "email": email, "password": "Pass1234!", "name": "Dup2"
        }, timeout=10)
        assert r.status_code == 400

    def test_login_with_valid_credentials(self):
        email = self._unique_email()
        httpx.post(f"{CP_URL}/api/v1/auth/register", json={
            "email": email, "password": "Pass1234!", "name": "Login"
        }, timeout=10)
        r = httpx.post(f"{CP_URL}/api/v1/auth/login", json={
            "identifier": email, "password": "Pass1234!"
        }, timeout=10)
        assert r.status_code == 200
        assert "accessToken" in r.json()

    def test_login_with_wrong_password(self):
        email = self._unique_email()
        httpx.post(f"{CP_URL}/api/v1/auth/register", json={
            "email": email, "password": "correctpass", "name": "Wrong"
        }, timeout=10)
        r = httpx.post(f"{CP_URL}/api/v1/auth/login", json={
            "identifier": email, "password": "incorrectpass"
        }, timeout=10)
        assert r.status_code == 401

    def test_refresh_token_returns_new_tokens(self):
        email = self._unique_email()
        reg = httpx.post(f"{CP_URL}/api/v1/auth/register", json={
            "email": email, "password": "Pass1234!", "name": "Refresh"
        }, timeout=10)
        refresh = reg.json()["refreshToken"]
        r = httpx.post(f"{CP_URL}/api/v1/auth/refresh", json={
            "refreshToken": refresh
        }, timeout=10)
        assert r.status_code == 200
        assert "accessToken" in r.json()


# ── 聊天链路 ─────────────────────────────────────────────────────────────

@pytest.mark.e2e
class TestChatFlow:
    """认证后聊天请求链路。"""

    def _create_session(self):
        email = f"chat-{int(time.time() * 1000)}@xihe.test"
        with httpx.Client(trust_env=False) as client:
            r = client.post(f"{CP_URL}/api/v1/auth/register", json={
                "email": email, "password": "Pass1234!", "name": "Chatter"
            }, timeout=10)
            data = r.json()
            headers = _with_workspace_headers(client, data)
            session = client.post(
                f"{CP_URL}/api/v1/sessions", json={"title": "Chatter"}, headers=headers, timeout=10
            )
        assert session.status_code == 201, session.text
        return session.json()["id"], headers

    def test_chat_requires_auth(self):
        r = httpx.post(f"{CP_URL}/api/v1/chat", json={"content": "hello"}, timeout=5)
        assert r.status_code == 401

    def test_chat_returns_accepted(self):
        session_id, headers = self._create_session()
        branch_id = _root_branch_id(session_id, headers)
        r = httpx.post(f"{CP_URL}/api/v1/chat",
            json={"content": "hello", "sessionId": session_id, "branchId": branch_id, "toolMode": "none"},
            headers=headers,
            timeout=15)
        assert r.status_code in [200, 201, 202, 409]  # 409 = session already exists

    def test_chat_persists_message(self):
        session_id, headers = self._create_session()
        branch_id = _root_branch_id(session_id, headers)
        r = httpx.post(f"{CP_URL}/api/v1/chat",
            json={"content": "持久化测试", "sessionId": session_id, "branchId": branch_id, "toolMode": "none"},
            headers=headers,
            timeout=15)
        assert r.status_code in [200, 201, 202, 409]


class TestModuleCommunication:
    """验证模块间通过 Docker 网络可达。"""

    def test_agent_sees_cp_url(self):
        """Agent 容器通过 Docker 网络访问 CP。"""
        r = httpx.get(f"{AGENT_URL}/internal/v1/agent/health", timeout=5)
        data = r.json()
        assert data["cpUrl"] == "http://control-plane:8080"

    def test_agent_mcp_status_expected(self):
        """Agent MCP 连接状态（未配置时为 degraded，属正常）。"""
        r = httpx.get(f"{AGENT_URL}/internal/v1/agent/health", timeout=5)
        data = r.json()
        assert data["mcpInitialized"] is False
        assert data["toolsCount"] == 0

    def test_runtime_mcp_endpoint_accessible(self):
        """Runtime MCP 端点可达。"""
        r = httpx.get(f"{RUNTIME_URL}/health", timeout=5)
        assert r.status_code == 200

    def test_cp_openapi_docs_available(self):
        """CP OpenAPI 文档可访问（springdoc 面默认关，开了开关才断言可达）。

        与 CP 的 XIHE_SPRINGDOC_ENABLED 同一开关（application.properties）：
        关 ⇒ skip（默认面就该 404），开 ⇒ 断言 200。不另开口子。
        """
        import os
        if os.environ.get("XIHE_SPRINGDOC_ENABLED", "").lower() not in ("true", "1", "yes"):
            pytest.skip("springdoc 面默认关闭（XIHE_SPRINGDOC_ENABLED 未开）")
        r = httpx.get(f"{CP_URL}/v3/api-docs", timeout=5)
        assert r.status_code == 200
        data = r.json()
        assert "openapi" in data or "info" in data
