"""CP-mediated DashScope Multimodal-Embedding adapter.

V1 is pinned to ``tongyi-embedding-vision-flash-2026-03-06`` at dimension 768
via the dedicated Multimodal-Embedding endpoint. The Agent renders the native
DashScope body but sends it to CP's ``/internal/v1/llm/embed`` face: CP owns the
provider endpoint, credential and auth header. The Agent only carries the
one-use connection lease and its own service token, never a provider Bearer.
"""

import base64
import json
import math
import uuid
from typing import Any
from urllib.parse import urlsplit

import httpx
from langchain_core.embeddings import Embeddings
from loguru import logger

SUPPORTED_MODEL = "tongyi-embedding-vision-flash-2026-03-06"
SUPPORTED_DIMENSION = 768
EMBEDDING_API_TYPE_ID = "dashscope-multimodal-embedding"
EMBEDDING_API_TYPE_VERSION = 1


class EmbeddingProviderError(RuntimeError):
    """Stable embedding provider failure categories; never carries raw payload."""

    def __init__(self, code: str, status: int):
        super().__init__(code)
        self.code = code
        self.status = status


def validate_profile(profile: dict[str, Any]) -> None:
    """Fail closed on any profile/model/dimension outside the V1 contract."""
    if not isinstance(profile, dict):
        raise EmbeddingProviderError("EMBEDDING_PROFILE_CONFLICT", 409)
    if profile.get("apiTypeId") != EMBEDDING_API_TYPE_ID:
        raise EmbeddingProviderError("API_TYPE_OPERATION_MISMATCH", 400)
    if profile.get("apiTypeVersion") != EMBEDDING_API_TYPE_VERSION:
        raise EmbeddingProviderError("API_TYPE_OPERATION_MISMATCH", 400)
    if profile.get("modelId") != SUPPORTED_MODEL:
        raise EmbeddingProviderError("EMBEDDING_MODEL_UNSUPPORTED", 400)
    if profile.get("dimension") != SUPPORTED_DIMENSION:
        raise EmbeddingProviderError("EMBEDDING_DIMENSION_MISMATCH", 502)
    connection_id = profile.get("providerConnectionId")
    owner_type = profile.get("connectionOwnerType")
    owner_id = profile.get("connectionOwnerId")
    workspace_id = profile.get("workspaceId")
    if not connection_id or not owner_type or not owner_id or not workspace_id:
        raise EmbeddingProviderError("EMBEDDING_PROFILE_CONFLICT", 409)


class CpMultimodalEmbeddings(Embeddings):
    """Request-scoped CP dispatch sender + LangChain adapter.

    The only network destination is CP. The provider credential is redeemed by
    CP from the lease; it never enters this process.
    """

    def __init__(
        self,
        *,
        cp_url: str,
        service_token: str,
        lease: str,
        connection_revision: int | None = None,
        request_id: str | None = None,
        model_id: str = SUPPORTED_MODEL,
        timeout: float = 30.0,
    ):
        if not cp_url or not service_token or not lease:
            raise EmbeddingProviderError("EMBEDDING_PROFILE_CONFLICT", 409)
        parsed = urlsplit(cp_url)
        if parsed.scheme not in {"http", "https"} or not parsed.netloc or parsed.query or parsed.fragment:
            raise EmbeddingProviderError("EMBEDDING_PROFILE_CONFLICT", 409)
        self._cp_url = cp_url.rstrip("/")
        self._service_token = service_token
        self._lease = lease
        self._connection_revision = connection_revision
        self._request_id = request_id or str(uuid.uuid4())
        self._timeout = timeout
        self.model = model_id
        self.dimension = SUPPORTED_DIMENSION

    async def embed(self, text: str) -> list[float]:
        vectors = await self.embed_batch([text])
        return vectors[0]

    async def embed_batch(self, texts: list[str]) -> list[list[float]]:
        body = {
            "model": self.model,
            "input": {"contents": [{"text": text} for text in texts]},
            "parameters": {"dimension": SUPPORTED_DIMENSION},
        }
        payload = json.dumps(
            body,
            ensure_ascii=False,
            separators=(",", ":"),
        ).encode("utf-8")
        envelope: dict[str, Any] = {
            "lease": self._lease,
            "apiTypeId": EMBEDDING_API_TYPE_ID,
            "apiTypeVersion": EMBEDDING_API_TYPE_VERSION,
            "bodyBase64": base64.b64encode(payload).decode("ascii"),
        }
        if self._connection_revision is not None:
            envelope["connectionRevision"] = self._connection_revision
        url = f"{self._cp_url}/internal/v1/llm/embed"
        try:
            async with httpx.AsyncClient(timeout=self._timeout, trust_env=False, follow_redirects=False) as client:
                response = await client.post(
                    url,
                    json=envelope,
                    headers={
                        "Authorization": f"Bearer {self._service_token}",
                        "X-Request-Id": self._request_id,
                    },
                )
        except httpx.HTTPError:
            logger.warning("CP embedding dispatch transport failure")
            raise EmbeddingProviderError("EMBEDDING_PROVIDER_UNREACHABLE", 502)
        if response.status_code in (401, 403):
            raise EmbeddingProviderError("EMBEDDING_DISPATCH_AUTH_FAILED", 502)
        if response.status_code != 200:
            logger.warning("CP embedding dispatch rejected status={}", response.status_code)
            raise EmbeddingProviderError("EMBEDDING_PROVIDER_UNREACHABLE", 502)
        try:
            payload = response.json()
        except ValueError:
            raise EmbeddingProviderError("EMBEDDING_RESPONSE_INVALID", 502)
        return _parse_embeddings(payload, len(texts))

    # LangChain Embeddings interface
    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        raise NotImplementedError("Use aembed_documents() in async context")

    def embed_query(self, text: str) -> list[float]:
        raise NotImplementedError("Use aembed_query() in async context")

    async def aembed_documents(self, texts: list[str]) -> list[list[float]]:
        return await self.embed_batch(texts)

    async def aembed_query(self, text: str) -> list[float]:
        return await self.embed(text)


def _parse_embeddings(payload: dict[str, Any], expected: int) -> list[list[float]]:
    output = payload.get("output") if isinstance(payload, dict) else None
    embeddings = output.get("embeddings") if isinstance(output, dict) else None
    if not isinstance(embeddings, list) or len(embeddings) != expected:
        raise EmbeddingProviderError("EMBEDDING_RESPONSE_INVALID", 502)
    vectors: list[list[float]] = []
    for item in embeddings:
        if not isinstance(item, dict) or item.get("type") != "text":
            raise EmbeddingProviderError("EMBEDDING_RESPONSE_INVALID", 502)
        vector = item.get("embedding")
        if not isinstance(vector, list) or len(vector) != SUPPORTED_DIMENSION:
            raise EmbeddingProviderError("EMBEDDING_DIMENSION_MISMATCH", 502)
        if not all(
            isinstance(value, (int, float))
            and not isinstance(value, bool)
            and math.isfinite(value)
            for value in vector
        ):
            raise EmbeddingProviderError("EMBEDDING_RESPONSE_INVALID", 502)
        vectors.append([float(value) for value in vector])
    return vectors

