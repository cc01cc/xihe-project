"""The Agent RAG surface is retired; CP owns embedding and RAG data."""

from xihe_agent.main import app


def test_agent_has_no_rag_embed_or_data_routes() -> None:
    paths = {getattr(route, "path", "") for route in app.routes}

    assert not any(path.startswith("/internal/v1/agent/rag") for path in paths)


def test_agent_has_no_model_discovery_routes() -> None:
    paths = {getattr(route, "path", "") for route in app.routes}

    assert "/internal/v1/agent/models" not in paths
    assert "/internal/v1/agent/embedding-models" not in paths
