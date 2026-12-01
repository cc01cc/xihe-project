"""Embed-only internal RAG contract."""

from unittest.mock import AsyncMock

import httpx
import pytest
from fastapi import FastAPI

from xihe_agent import app_state
from xihe_agent.api import rag as rag_api
from xihe_agent.api.shared import verify_api_token
from xihe_agent.rag.dashscope import SUPPORTED_DIMENSION, SUPPORTED_MODEL, EmbeddingProviderError

PROFILE = {
    "workspaceId": "workspace-fixture",
    "connectionOwnerType": "user",
    "connectionOwnerId": "user-fixture",
    "providerConnectionId": "embedding-connection",
    "providerId": "dashscope",
    "connectionRevision": 4,
    "apiTypeId": "dashscope-multimodal-embedding",
    "apiTypeVersion": 1,
    "modelId": SUPPORTED_MODEL,
    "dimension": SUPPORTED_DIMENSION,
}

GRANT = {
    "operation": "embedding",
    "apiTypeId": "dashscope-multimodal-embedding",
    "apiTypeVersion": 1,
    "model": SUPPORTED_MODEL,
    "provider": "dashscope",
    "connectionRevision": 4,
    "apiKey": "fixture-only",
    "baseUrl": "https://fixture.invalid/api/v1",
}


@pytest.fixture
def app() -> FastAPI:
    app = FastAPI()
    app.include_router(rag_api.router)
    app.dependency_overrides[verify_api_token] = lambda: None
    return app


async def _post(app, path: str, payload: dict):
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://agent-fixture") as client:
        return await client.post(path, json=payload)


@pytest.mark.asyncio
async def test_embed_batch_preserves_order_and_contract(app, monkeypatch):
    redeem = AsyncMock(return_value=GRANT)
    monkeypatch.setattr(app_state.config_client, "redeem_provider_lease", redeem)
    vectors = [[0.1] * SUPPORTED_DIMENSION, [0.2] * SUPPORTED_DIMENSION]
    monkeypatch.setattr(
        rag_api.DashScopeEmbeddings,
        "embed_batch",
        AsyncMock(return_value=vectors),
    )

    response = await _post(
        app,
        "/internal/v1/agent/rag/embed",
        {"embeddingProfile": PROFILE, "embeddingCredentialLease": "one-use", "texts": ["first", "second"]},
    )

    assert response.status_code == 200
    assert response.json() == {
        "status": "ok",
        "model": SUPPORTED_MODEL,
        "dimension": SUPPORTED_DIMENSION,
        "vectors": vectors,
    }
    assert redeem.await_args.args[0]["lease"] == "one-use"


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "payload,code,status",
    [
        ({"texts": ["x"], "embeddingCredentialLease": "one-use"}, "EMBEDDING_PROFILE_REQUIRED", 409),
        ({"embeddingProfile": PROFILE, "texts": ["x"]}, "PROVIDER_CREDENTIAL_LEASE_INVALID", 409),
        (
            {"embeddingProfile": PROFILE, "embeddingCredentialLease": "one-use", "texts": []},
            "RAG_EMBED_TEXTS_INVALID",
            422,
        ),
        (
            {"embeddingProfile": PROFILE, "embeddingCredentialLease": "one-use", "texts": ["x"] * 65},
            "RAG_EMBED_TEXTS_INVALID",
            422,
        ),
        (
            {"embeddingProfile": PROFILE, "embeddingCredentialLease": "one-use", "texts": ["x" * 60_001]},
            "RAG_EMBED_TEXTS_INVALID",
            422,
        ),
        (
            {"embeddingProfile": PROFILE, "embeddingCredentialLease": "one-use", "texts": [1]},
            "RAG_EMBED_TEXTS_INVALID",
            422,
        ),
    ],
)
async def test_embed_input_validation(app, monkeypatch, payload, code, status):
    monkeypatch.setattr(app_state.config_client, "redeem_provider_lease", AsyncMock(return_value=GRANT))
    embed = AsyncMock()
    monkeypatch.setattr(rag_api.DashScopeEmbeddings, "embed_batch", embed)

    response = await _post(app, "/internal/v1/agent/rag/embed", payload)

    assert response.status_code == status
    assert response.json()["code"] == code
    embed.assert_not_awaited()


@pytest.mark.asyncio
async def test_embed_rejects_wrong_vector_dimension(app, monkeypatch):
    monkeypatch.setattr(app_state.config_client, "redeem_provider_lease", AsyncMock(return_value=GRANT))
    monkeypatch.setattr(
        rag_api.DashScopeEmbeddings,
        "embed_batch",
        AsyncMock(return_value=[[0.1] * 3]),
    )

    response = await _post(
        app,
        "/internal/v1/agent/rag/embed",
        {"embeddingProfile": PROFILE, "embeddingCredentialLease": "one-use", "texts": ["x"]},
    )

    assert response.status_code == 502
    assert response.json()["code"] == "EMBEDDING_DIMENSION_MISMATCH"
    assert "vectors" not in response.json()


@pytest.mark.asyncio
async def test_embed_maps_provider_error_without_payload(app, monkeypatch):
    monkeypatch.setattr(app_state.config_client, "redeem_provider_lease", AsyncMock(return_value=GRANT))
    monkeypatch.setattr(
        rag_api.DashScopeEmbeddings,
        "embed_batch",
        AsyncMock(side_effect=EmbeddingProviderError("EMBEDDING_PROVIDER_UNREACHABLE", 502)),
    )

    response = await _post(
        app,
        "/internal/v1/agent/rag/embed",
        {
            "embeddingProfile": PROFILE,
            "embeddingCredentialLease": "one-use",
            "texts": ["secret provider payload"],
        },
    )

    assert response.status_code == 502
    assert response.json()["code"] == "EMBEDDING_PROVIDER_UNREACHABLE"
    assert "secret provider payload" not in response.text


@pytest.mark.asyncio
async def test_embed_rejects_lease_mismatch(app, monkeypatch):
    monkeypatch.setattr(
        app_state.config_client,
        "redeem_provider_lease",
        AsyncMock(return_value={**GRANT, "model": "wrong"}),
    )
    embed = AsyncMock()
    monkeypatch.setattr(rag_api.DashScopeEmbeddings, "embed_batch", embed)

    response = await _post(
        app,
        "/internal/v1/agent/rag/embed",
        {"embeddingProfile": PROFILE, "embeddingCredentialLease": "one-use", "texts": ["x"]},
    )

    assert response.status_code == 409
    assert response.json()["code"] == "EMBEDDING_LEASE_MISMATCH"
    embed.assert_not_awaited()


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "path",
    [
        "/internal/v1/agent/rag/ingest",
        "/internal/v1/agent/rag/search",
        "/internal/v1/agent/rag/stats",
        "/internal/v1/agent/rag/documents/doc-1/delete",
    ],
)
async def test_legacy_data_routes_are_absent(app, path):
    response = await _post(app, path, {})
    assert response.status_code == 404


@pytest.mark.asyncio
async def test_embedding_test_route_is_retained(app, monkeypatch):
    monkeypatch.setattr(app_state.config_client, "redeem_provider_lease", AsyncMock(return_value=GRANT))
    monkeypatch.setattr(
        rag_api.DashScopeEmbeddings,
        "embed",
        AsyncMock(return_value=[0.1] * SUPPORTED_DIMENSION),
    )

    response = await _post(
        app,
        "/internal/v1/agent/rag/embedding/test",
        {"embeddingProfile": PROFILE, "embeddingCredentialLease": "one-use"},
    )

    assert response.status_code == 200
    assert response.json()["status"] == "ok"
