import pytest

from xihe_agent.rag.embeddings import EmbeddingService, ProviderEmbeddings


class TestProviderEmbeddings:
    """task-1203: `LiteLLMEmbeddings` was renamed `ProviderEmbeddings`; the sync
    methods still refuse because the service is async-only."""

    def test_sync_embed_documents_raises_not_implemented(self):
        service = EmbeddingService(model="mock")
        adapter = ProviderEmbeddings(service)
        with pytest.raises(NotImplementedError):
            adapter.embed_documents(["test"])

    def test_sync_embed_query_raises_not_implemented(self):
        service = EmbeddingService(model="mock")
        adapter = ProviderEmbeddings(service)
        with pytest.raises(NotImplementedError):
            adapter.embed_query("test")


class TestEmbeddingService:
    def test_constructor_defaults_to_env_model(self):
        service = EmbeddingService()
        assert service.model is not None
        assert service.api_key is None
        assert service.dispatch is None

    def test_constructor_accepts_explicit_params(self):
        service = EmbeddingService(model="test-model", api_key="sk-test", api_base="https://test.ai/v1")
        assert service.model == "test-model"
        # Retained for call-site compatibility only — CP owns the credential now.
        assert service.api_key == "sk-test"
        assert service.api_base == "https://test.ai/v1"
        assert service.dispatch is None

    def test_constructor_accepts_dispatch_target(self):
        dispatch = {"cp_url": "http://cp.test", "run_token": "rt", "run_id": "run-1"}
        service = EmbeddingService(model="test-model", dispatch=dispatch)
        assert service.dispatch == dispatch

    @pytest.mark.asyncio
    async def test_embed_without_dispatch_is_refused(self):
        """task-1203 / D-1953: no local transport — a batch with no CP dispatch
        target must be refused instead of falling back to a provider SDK."""
        service = EmbeddingService(model="nonexistent-model", api_key="bad-key")
        with pytest.raises(ValueError, match="embedding dispatch target is required"):
            await service.embed("test")

    @pytest.mark.asyncio
    async def test_embed_with_incomplete_dispatch_is_refused(self):
        service = EmbeddingService(model="test-model", dispatch={"cp_url": "http://cp.test"})
        with pytest.raises(ValueError, match="embedding dispatch needs cp_url/run_token/run_id"):
            await service.embed("test")

    @pytest.mark.asyncio
    async def test_embed_raises_on_failure(self):
        # A dispatch target that no one is listening on: the failure is the
        # transport, which is what this test used to exercise with a provider key.
        service = EmbeddingService(
            model="nonexistent-model",
            dispatch={"cp_url": "http://127.0.0.1:1", "run_token": "rt", "run_id": "run-1"},
            timeout=1.0,
        )
        with pytest.raises(Exception):
            await service.embed("test")
