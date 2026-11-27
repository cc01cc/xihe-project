"""Embedding egress (task-1203): CP-mediated, no provider SDK.

The Agent never holds a provider credential for embeddings — CP owns the
connection, the endpoint and the auth header, exactly like the chat hop
(task-1202). A batch that carries a `dispatch` (CP url + run token + run id)
goes through `/internal/v1/llm/dispatch` as base64; a batch built without one is
refused rather than falling back to a direct provider call (D-1953).
"""

import base64
import json
import os
from typing import Any

import httpx
from langchain_core.embeddings import Embeddings
from loguru import logger

_EMBEDDING_API_TYPE_ID = "openai-embeddings"
_EMBEDDING_API_TYPE_VERSION = 1


def _default_model() -> str:
    return os.getenv("XIHE_EMBEDDING_MODEL", "text-embedding-3-small")


class EmbeddingService:
    def __init__(
        self,
        model: str | None = None,
        api_base: str | None = None,
        api_key: str | None = None,
        *,
        dispatch: dict[str, Any] | None = None,
        timeout: float = 60.0,
    ):
        self.model = model or _default_model()
        # Retained for call-site compatibility only: CP owns the endpoint and the
        # credential, so these are never used on the wire.
        self.api_base = api_base
        self.api_key = api_key
        self.dispatch = dispatch
        self.timeout = timeout

    def _envelope(self, texts: list[str]) -> tuple[str, dict[str, str], bytes]:
        if not self.dispatch:
            raise ValueError("embedding dispatch target is required (CP owns the credential)")
        cp_url = str(self.dispatch.get("cp_url") or "")
        run_token = str(self.dispatch.get("run_token") or "")
        run_id = str(self.dispatch.get("run_id") or "")
        if not (cp_url and run_token and run_id):
            raise ValueError("embedding dispatch needs cp_url/run_token/run_id")
        body = json.dumps(
            {"model": self.model, "input": texts},
            ensure_ascii=False,
            separators=(",", ":"),
        ).encode("utf-8")
        envelope = json.dumps(
            {
                "runId": run_id,
                "apiTypeId": _EMBEDDING_API_TYPE_ID,
                "apiTypeVersion": _EMBEDDING_API_TYPE_VERSION,
                "connectionRevision": self.dispatch.get("connection_revision"),
                "bodyBase64": base64.b64encode(body).decode("ascii"),
            },
            ensure_ascii=False,
            separators=(",", ":"),
        ).encode("utf-8")
        headers = {"Content-Type": "application/json", "Authorization": f"Bearer {run_token}"}
        return cp_url.rstrip("/") + "/internal/v1/llm/dispatch", headers, envelope

    async def _embed_many(self, texts: list[str]) -> list[list[float]]:
        url, headers, envelope = self._envelope(texts)
        try:
            async with httpx.AsyncClient(follow_redirects=False) as client:
                response = await client.post(url, headers=headers, content=envelope, timeout=self.timeout)
                if not 200 <= response.status_code < 300:
                    raise RuntimeError(
                        f"embedding dispatch rejected status={response.status_code} "
                        f"body={response.text[:200]}"
                    )
                payload = response.json()
            return [item["embedding"] for item in payload["data"]]
        except Exception as e:
            logger.error("Embedding dispatch failed: model=%s, error=%s", self.model, e, exc_info=True)
            raise

    async def embed(self, text: str) -> list[float]:
        return (await self._embed_many([text]))[0]

    async def embed_batch(self, texts: list[str]) -> list[list[float]]:
        return await self._embed_many(texts)


class ProviderEmbeddings(Embeddings):
    """LangChain ``Embeddings`` adapter wrapping ``EmbeddingService``.

    The core embedding implementation is ``EmbeddingService``, which has no
    LangChain dependency. This class only exists so ``langchain_postgres.PGVectorStore``
    can consume it through the LangChain ``Embeddings`` interface.
    """

    def __init__(self, service: EmbeddingService):
        self._service = service

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        raise NotImplementedError("Use aembed_documents() in async context")

    def embed_query(self, text: str) -> list[float]:
        raise NotImplementedError("Use aembed_query() in async context")

    async def aembed_documents(self, texts: list[str]) -> list[list[float]]:
        return await self._service.embed_batch(texts)

    async def aembed_query(self, text: str) -> list[float]:
        return await self._service.embed(text)
