"""CP-mediated DashScope embedding adapter tests."""

import base64
import json
from typing import Any

import httpx
import pytest

from xihe_agent.rag.dashscope import (
    SUPPORTED_DIMENSION,
    SUPPORTED_MODEL,
    CpMultimodalEmbeddings,
    EmbeddingProviderError,
    validate_profile,
)

PROFILE: dict[str, Any] = {
    "workspaceId": "11111111-1111-1111-1111-111111111111",
    "userId": "22222222-2222-2222-2222-222222222222",
    "connectionOwnerType": "USER",
    "connectionOwnerId": "22222222-2222-2222-2222-222222222222",
    "providerConnectionId": "33333333-3333-3333-3333-333333333333",
    "providerId": "dashscope-qwen",
    "connectionKey": "embedding",
    "connectionRevision": 3,
    "apiTypeId": "dashscope-multimodal-embedding",
    "apiTypeVersion": 1,
    "modelId": SUPPORTED_MODEL,
    "dimension": SUPPORTED_DIMENSION,
    "profileScope": "user",
    "connectionOwnerScope": "user",
    "modelSource": "profile",
}


def vector(dim=SUPPORTED_DIMENSION):
    return [0.01 * (index % 7) for index in range(dim)]


class Recorder:
    def __init__(self):
        self.requests: list[dict[str, Any]] = []

    async def handle(self, request: httpx.Request) -> httpx.Response:
        envelope = json.loads(request.content.decode("utf-8"))
        body = json.loads(base64.b64decode(envelope["bodyBase64"]))
        self.requests.append(
            {
                "path": request.url.path,
                "authorization": request.headers.get("Authorization", ""),
                "envelope": envelope,
                "body": body,
            }
        )
        return httpx.Response(
            200,
            json={
                "output": {
                    "embeddings": [
                        {"type": "text", "embedding": vector()} for _ in range(len(body["input"]["contents"]))
                    ]
                },
                "usage": {"total_tokens": 1},
                "request_id": "probe-1",
            },
        )


@pytest.mark.asyncio
async def test_dashscope_wire_body_and_path():
    recorder = Recorder()
    original = httpx.AsyncClient.send

    async def send(self, request, **kwargs):
        return await recorder.handle(request)

    httpx.AsyncClient.send = send
    try:
        adapter = CpMultimodalEmbeddings(
            cp_url="https://cp.fixture",
            service_token="service-token-fixture",
            lease="lease-fixture",
            connection_revision=3,
            request_id="request-fixture",
        )
        vectors = await adapter.embed_batch(["a", "b"])
    finally:
        httpx.AsyncClient.send = original
    assert len(vectors) == 2
    assert all(len(item) == SUPPORTED_DIMENSION for item in vectors)
    wire = recorder.requests[0]
    assert wire["path"] == "/internal/v1/llm/embed"
    assert wire["authorization"] == "Bearer service-token-fixture"
    assert wire["envelope"]["lease"] == "lease-fixture"
    assert wire["envelope"]["apiTypeId"] == "dashscope-multimodal-embedding"
    assert wire["envelope"]["connectionRevision"] == 3
    assert "apiKey" not in wire["envelope"]
    assert wire["body"]["model"] == SUPPORTED_MODEL
    assert wire["body"]["parameters"] == {"dimension": SUPPORTED_DIMENSION}
    assert wire["body"]["input"]["contents"][0] == {"text": "a"}


@pytest.mark.asyncio
async def test_dashscope_error_mapping():
    adapter = CpMultimodalEmbeddings(
        cp_url="https://cp.fixture",
        service_token="service-token-fixture",
        lease="lease-fixture",
    )
    original = httpx.AsyncClient.send

    async def unauthorized(self, request, **kwargs):
        return httpx.Response(401, json={"code": "InvalidApiKey"})

    async def unreachable(self, request, **kwargs):
        raise httpx.ConnectError("boom")

    async def malformed(self, request, **kwargs):
        return httpx.Response(200, json={"output": {"embeddings": []}})

    async def wrong_dimension(self, request, **kwargs):
        return httpx.Response(
            200,
            json={"output": {"embeddings": [{"type": "text", "embedding": vector(1024)}]}},
        )

    cases = [
        (unauthorized, "EMBEDDING_DISPATCH_AUTH_FAILED"),
        (unreachable, "EMBEDDING_PROVIDER_UNREACHABLE"),
        (malformed, "EMBEDDING_RESPONSE_INVALID"),
        (wrong_dimension, "EMBEDDING_DIMENSION_MISMATCH"),
    ]
    for handler, expected in cases:
        httpx.AsyncClient.send = handler
        try:
            with pytest.raises(EmbeddingProviderError) as exc:
                await adapter.embed("probe")
            assert exc.value.code == expected
        finally:
            httpx.AsyncClient.send = original


def test_profile_validation_fail_closed():
    with pytest.raises(EmbeddingProviderError):
        validate_profile({"apiTypeId": "openai-chat-completions"})
    with pytest.raises(EmbeddingProviderError):
        validate_profile({**PROFILE, "modelId": "text-embedding-3-small"})
    with pytest.raises(EmbeddingProviderError):
        validate_profile({**PROFILE, "dimension": 1024})
    without_owner = {key: value for key, value in PROFILE.items() if key != "workspaceId"}
    with pytest.raises(EmbeddingProviderError):
        validate_profile(without_owner)
    validate_profile(PROFILE)
