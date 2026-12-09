"""
跨模块集成测试 conftest。
宿主栈由 host 集成 runner 起栈（`mise run test:integration` / `mise run dev:host`）；
本文件只复用可达服务，不启动、也不要求 Docker Compose。
"""
import os

import httpx
import pytest

CP_URL = os.environ.get("XIHE_CP_URL", "http://localhost:8080")
AGENT_URL = os.environ.get("XIHE_AGENT_URL", "http://localhost:8000")
RUNTIME_URL = os.environ.get("XIHE_RUNTIME_URL", "http://localhost:8001")

def _check_service(url: str, timeout: int = 3) -> bool:
    try:
        r = httpx.get(f"{url}/health", timeout=timeout) if "health" not in url else httpx.get(url, timeout=timeout)
        return r.status_code == 200
    except Exception:
        return False

@pytest.fixture(scope="session")
def backend_stack():
    """返回 host runner 已启动的服务 URL（工作区由测试按需显式创建）。"""
    # 验证 CP 可达
    if not _check_service(f"{CP_URL}/actuator/health"):
        pytest.skip("CP not running at " + CP_URL)

    return {
        "cp_url": CP_URL,
        "agent_url": AGENT_URL,
        "runtime_url": RUNTIME_URL,
    }
