"""Internal embed-only RAG routes.

The Control Plane owns RAG data, retrieval and durable audit. The Agent only
turns bounded text batches into vectors through a request-scoped embedding
profile and credential lease.
"""

from typing import Any

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse
from loguru import logger

from xihe_agent.api.shared import problem_details, verify_api_token
from xihe_agent.config_client import ProviderLeaseError
from xihe_agent.rag.dashscope import (
    SUPPORTED_DIMENSION,
    SUPPORTED_MODEL,
    DashScopeEmbeddings,
    EmbeddingProviderError,
    validate_profile,
)

router = APIRouter()

MAX_EMBED_TEXTS = 64
MAX_EMBED_TOTAL_CHARS = 60_000
RAG_EMBED_TEXTS_INVALID = "RAG_EMBED_TEXTS_INVALID"


def _request_id(request: Request) -> str:
    """Correlate with the middleware id when the caller sends none."""
    return getattr(request.state, "request_id", "") or request.headers.get("X-Request-Id") or ""


def _problem(request_id: str, exc: EmbeddingProviderError) -> JSONResponse:
    return problem_details(request_id, exc.status, exc.code, exc.code)


def _profile(payload: dict[str, Any]) -> dict[str, Any]:
    profile = payload.get("embeddingProfile")
    if not isinstance(profile, dict):
        raise EmbeddingProviderError("EMBEDDING_PROFILE_REQUIRED", 409)
    validate_profile(profile)
    return profile


def _texts(payload: dict[str, Any]) -> list[str]:
    texts = payload.get("texts")
    if not isinstance(texts, list) or not 1 <= len(texts) <= MAX_EMBED_TEXTS:
        raise EmbeddingProviderError(RAG_EMBED_TEXTS_INVALID, 422)
    if not all(isinstance(text, str) for text in texts):
        raise EmbeddingProviderError(RAG_EMBED_TEXTS_INVALID, 422)
    if sum(len(text) for text in texts) > MAX_EMBED_TOTAL_CHARS:
        raise EmbeddingProviderError(RAG_EMBED_TEXTS_INVALID, 422)
    return texts


async def _redeem(profile: dict[str, Any], lease: Any) -> dict[str, Any]:
    from xihe_agent.app_state import config_client

    if not isinstance(lease, str) or not lease:
        raise EmbeddingProviderError("PROVIDER_CREDENTIAL_LEASE_INVALID", 409)
    return await config_client.redeem_provider_lease(
        {
            "lease": lease,
            "runId": None,
            "providerConnectionId": profile.get("providerConnectionId"),
            "providerId": profile.get("providerId"),
            "model": profile.get("modelId"),
            "connectionRevision": profile.get("connectionRevision"),
        }
    )


def _validate_grant(profile: dict[str, Any], grant: dict[str, Any]) -> None:
    if (
        grant.get("operation") != "embedding"
        or grant.get("apiTypeId") != profile.get("apiTypeId")
        or grant.get("apiTypeVersion") != profile.get("apiTypeVersion")
        or grant.get("model") != profile.get("modelId")
        or grant.get("provider") != profile.get("providerId")
        or grant.get("connectionRevision") != profile.get("connectionRevision")
    ):
        raise EmbeddingProviderError("EMBEDDING_LEASE_MISMATCH", 409)


def _adapter(grant: dict[str, Any]) -> DashScopeEmbeddings:
    return DashScopeEmbeddings(
        api_key=grant.get("apiKey") or "",
        base_url=grant.get("baseUrl") or "",
    )


@router.post("/internal/v1/agent/rag/embed", dependencies=[Depends(verify_api_token)])
async def rag_embed(request: Request) -> JSONResponse:
    """Embed one bounded batch; vectors preserve request order."""
    request_id = _request_id(request)
    try:
        payload = await request.json()
        if not isinstance(payload, dict):
            raise EmbeddingProviderError(RAG_EMBED_TEXTS_INVALID, 422)
        profile = _profile(payload)
        texts = _texts(payload)
        grant = await _redeem(profile, payload.get("embeddingCredentialLease"))
        _validate_grant(profile, grant)
        vectors = await _adapter(grant).embed_batch(texts)
        if len(vectors) != len(texts):
            raise EmbeddingProviderError("EMBEDDING_RESPONSE_INVALID", 502)
        if any(len(vector) != SUPPORTED_DIMENSION for vector in vectors):
            raise EmbeddingProviderError("EMBEDDING_DIMENSION_MISMATCH", 502)
    except EmbeddingProviderError as exc:
        return _problem(request_id, exc)
    except ProviderLeaseError as exc:
        return problem_details(request_id, exc.status, exc.code, exc.code)
    except ValueError:
        return problem_details(request_id, 400, "INVALID_REQUEST", "Invalid JSON request body")
    except Exception as exc:
        logger.opt(exception=exc).error("RAG embed failed requestId={}", request_id)
        return problem_details(request_id, 502, "RAG_EMBED_FAILED", "Embedding request failed")
    return JSONResponse(
        status_code=200,
        headers={"X-Request-Id": request_id},
        content={
            "status": "ok",
            "model": SUPPORTED_MODEL,
            "dimension": SUPPORTED_DIMENSION,
            "vectors": vectors,
        },
    )


@router.post("/internal/v1/agent/rag/embedding/test", dependencies=[Depends(verify_api_token)])
async def rag_embedding_test(request: Request) -> JSONResponse:
    """One provider request; response is sanitized model/dimension/requestId only."""
    request_id = _request_id(request)
    try:
        payload = await request.json()
        if not isinstance(payload, dict):
            raise EmbeddingProviderError("EMBEDDING_PROFILE_REQUIRED", 409)
        profile = _profile(payload)
        grant = await _redeem(profile, payload.get("embeddingCredentialLease"))
        _validate_grant(profile, grant)
        vector = await _adapter(grant).embed("xihe embedding test")
        if len(vector) != SUPPORTED_DIMENSION:
            raise EmbeddingProviderError("EMBEDDING_DIMENSION_MISMATCH", 502)
    except EmbeddingProviderError as exc:
        return _problem(request_id, exc)
    except ProviderLeaseError as exc:
        return problem_details(request_id, exc.status, exc.code, exc.code)
    except ValueError:
        return problem_details(request_id, 400, "INVALID_REQUEST", "Invalid JSON request body")
    return JSONResponse(
        status_code=200,
        headers={"X-Request-Id": request_id},
        content={
            "status": "ok",
            "model": SUPPORTED_MODEL,
            "dimension": SUPPORTED_DIMENSION,
            "requestId": request_id,
        },
    )
