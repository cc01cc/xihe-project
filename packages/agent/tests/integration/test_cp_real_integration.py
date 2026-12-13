"""
T3 real integration test for Agent ↔ CP.
Requires a running CP instance at localhost:{XIHE_CP_PORT}.
Run with: uv run pytest tests/integration/test_cp_real_integration.py -v

This file covers the auth/health/MCP legs plus the Agent process readiness
contract against the REAL CP/Agent/PostgreSQL partial-stack profile.

Two former legs — the branch-context snapshot probe and the Agent LLM-input
source probe — were deleted rather than re-gated. Both started with an
unconditional `pytest.skip(...)`, so their ~145 assertion lines were unreachable
(dead test surface), and their expectations had drifted from the current CP
contract: run-scope violations now fail closed with 403 RUN_LEASE_SCOPE_DENIED /
409 BRANCH_RUN_MISMATCH instead of 404 RUN_NOT_FOUND. Their intent is covered
elsewhere: branch-scoped Agent context by
tests/unit/test_branch_context_projection.py; the CP-side branch selector and
fail-closed matrix by BranchFailClosedMatrixIntegrationTest +
BranchContextIsolationIntegrationTest in packages/control-plane; real CP
run-Lease wire acceptance by tests/integration/test_run_lease_real_cp.py.
"""

import os
import time

import httpx
import pytest

pytestmark = [pytest.mark.integration]


CP_PORT = int(os.environ.get("XIHE_CP_PORT", "12631"))
CP_URL = f"http://localhost:{CP_PORT}"
AGENT_PORT = int(os.environ.get("XIHE_AGENT_PORT", "12632"))
AGENT_URL = os.environ.get("XIHE_AGENT_URL", f"http://localhost:{AGENT_PORT}")


def is_cp_running() -> bool:
    try:
        r = httpx.get(f"{CP_URL}/actuator/health", timeout=2)
        return r.status_code == 200
    except Exception:
        return False


cp_available = is_cp_running()


@pytest.mark.integration
@pytest.mark.docker
@pytest.mark.skipif(not cp_available, reason=f"CP server not reachable at {CP_URL}")
class TestAgentCPRealIntegration:
    """Tests requiring a running CP instance at localhost:{CP_PORT}."""

    def test_cp_health_accessible(self):
        r = httpx.get(f"{CP_URL}/actuator/health", timeout=5)
        assert r.status_code == 200
        assert r.json()["status"] == "UP"

    def test_auth_register_and_login(self):
        email = f"test-{time.time():.0f}@test.com"
        r = httpx.post(
            f"{CP_URL}/api/v1/auth/register",
            json={"email": email, "password": "Pass1234!", "name": "Test"},
            timeout=10,
        )
        assert r.status_code in (200, 201)
        token = r.json().get("accessToken")
        if not token:
            pytest.skip("Register did not return token")

        r = httpx.post(
            f"{CP_URL}/api/v1/auth/login",
            json={"identifier": email, "password": "Pass1234!"},
            timeout=10,
        )
        assert r.status_code == 200
        assert "accessToken" in r.json()

    def test_chat_endpoint_requires_auth(self):
        r = httpx.post(f"{CP_URL}/api/v1/chat", json={"content": "hi"}, timeout=5)
        assert r.status_code == 401

    def test_chat_endpoint_rejects_missing_session_with_explicit_branch(self):
        # 对齐当前库状态：POST /chat 的 SSE gate
        # （SSE_SUBSCRIPTION_REQUIRED 409）先于 session 存在性检查，且 SSE
        # 订阅本身对缺失 session 即 404——因此本用例覆盖两处真实拒绝面：
        # ① SSE 订阅对缺失会话显式 SESSION_NOT_FOUND（原「chat 404」意图由
        #    events 端点承接——从未存在的会话不可能有 emitter，chat 的
        #    requireCurrent 404 分支只在「已订阅后会话被删」时可达）；
        # ② chat 端点在无订阅时 409。
        missing = "00000000-0000-0000-0000-000000000000"
        email = f"chat-{time.time():.0f}@test.com"
        r = httpx.post(
            f"{CP_URL}/api/v1/auth/register",
            json={"email": email, "password": "Pass1234!", "name": "Test"},
            timeout=10,
        )
        assert r.status_code in (200, 201)
        auth = r.json()
        token = auth["accessToken"]

        # ① 缺失会话在 SSE 订阅面被显式拒绝（原断言的 session-missing 意图）。
        r = httpx.get(
            f"{CP_URL}/api/v1/events",
            params={"sessionId": missing},
            headers={
                "Authorization": f"Bearer {token}",
                "X-Workspace-Id": auth["workspaceId"],
            },
            timeout=10,
        )
        assert r.status_code == 404
        assert r.json()["code"] == "SESSION_NOT_FOUND"

        # ② chat 端点在 SSE gate 处 409（不可能带缺失会话的订阅）。
        r = httpx.post(
            f"{CP_URL}/api/v1/chat",
            json={
                "content": "hello",
                "sessionId": missing,
                "branchId": "00000000-0000-0000-0000-000000000000",
            },
            headers={
                "Authorization": f"Bearer {token}",
                "X-Workspace-Id": auth["workspaceId"],
            },
            timeout=10,
        )
        assert r.status_code == 409
        assert r.json()["code"] == "SSE_SUBSCRIPTION_REQUIRED"

    def test_mcp_endpoint_returns_response(self):
        r = httpx.post(
            f"{CP_URL}/api/v1/mcp",
            json={
                "jsonrpc": "2.0",
                "method": "tools/list",
                "params": {},
                "id": 1,
            },
            timeout=10,
        )
        assert r.status_code in [200, 401, 404, 500]

    def test_agent_process_health_and_llm_readiness_is_explicit(self):
        r = httpx.get(f"{AGENT_URL}/internal/v1/agent/health", timeout=10)
        assert r.status_code == 200, r.text
        body = r.json()
        assert body["liveness"] in ("up", "starting"), body
        # llmReady contract (packages/agent/AGENTS.md): independent from HTTP
        # liveness and fail-closed through an explicit state, never implicit.
        assert body["llmReady"] in (
            "missing_credentials",
            "invalid_credentials",
            "unreachable",
            "model_unavailable",
            "ready",
        ), f"LLM readiness must be reported explicitly, got {body['llmReady']!r}"
        assert body.get("llm") is not None, "LLM readiness detail must be exposed"
