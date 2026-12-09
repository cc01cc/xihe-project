"""Frozen Run configuration projection and process-level snapshot helpers."""

from xihe_agent.config_snapshot import (
    RUN_CONFIG_DOMAINS,
    RunConfigSnapshot,
    process_config_snapshot,
    run_payload_snapshot,
)


def test_run_config_domains_match_cp_projection():
    assert RUN_CONFIG_DOMAINS == ("model-config", "agent-config")


def test_process_config_snapshot_reads_only_run_domains():
    from xihe_agent.config_client import ConfigClient

    client = ConfigClient(cp_url="http://cp.invalid", api_token="t", workspace_id="ws-process")
    client._effective_cache = {
        "model-config": {"model": "mock"},
        "agent-config": {"useSupervisor": "true"},
        "logging": {"levelAgent": "debug"},
        "rag": {"topK": "4"},
    }

    snapshot = process_config_snapshot(client)

    assert snapshot.workspace_id == "ws-process"
    assert snapshot.entries == {
        "model-config": {"model": "mock"},
        "agent-config": {"useSupervisor": "true"},
    }


def test_run_payload_snapshot_projects_frozen_values():
    snapshot = run_payload_snapshot(
        {
            "values": {
                "model-config": {"modelParams": '{"mock":{"timeout":12}}'},
                "agent-config": {"useSupervisor": "true", "ignored": None},
            },
            "digest": "digest-1",
            "boundsRevision": "bounds-1",
        },
        "ws-run",
        "u-run",
    )

    assert snapshot is not None
    assert snapshot.workspace_id == "ws-run"
    assert snapshot.user_id == "u-run"
    assert snapshot.domain_entries("model-config") == {"modelParams": '{"mock":{"timeout":12}}'}
    assert snapshot.domain_entries("agent-config") == {"useSupervisor": "true"}


def test_run_payload_snapshot_requires_values_object():
    assert run_payload_snapshot(None, None, None) is None
    assert run_payload_snapshot({"values": []}, None, None) is None


def test_merge_order_snapshot_then_user_then_workspace():
    snapshot = RunConfigSnapshot(
        workspace_id="ws",
        user_id="u",
        entries={"model-config": {"timeout": "30", "temperature": "0.9"}},
    )

    merged = snapshot.merge(
        "model-config",
        {"model-config": {"temperature": "0.5", "maxTokens": "2048"}},
        {"model-config": {"temperature": "0.1"}},
    )

    assert merged == {"timeout": "30", "temperature": "0.1", "maxTokens": "2048"}
    assert snapshot.entries["model-config"]["temperature"] == "0.9"


def test_get_bool_treats_absent_as_false():
    snapshot = RunConfigSnapshot(
        workspace_id=None,
        user_id=None,
        entries={"agent-config": {"useSupervisor": "true", "useRegistry": "false"}},
    )

    assert snapshot.get_bool("agent-config", "useSupervisor") is True
    assert snapshot.get_bool("agent-config", "useRegistry") is False
    assert snapshot.get_bool("agent-config", "unknown") is False
