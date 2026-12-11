"""P1: registered read-tool results survive the checkpoint boundary.

The real failure this lane fixes was user-visible: a model called
``list_session_participants`` and then reported that the platform withheld the
result. The cause was not the projection text itself — it was the missing
per-tool schema, which made the checkpoint saver reject the state and CP mask
the *durable* copy.

These tests lock three properties:

1. A reviewed read tool projects to a bounded, allowlisted object.
2. Unknown fields and oversized values are rejected, never truncated silently
   into the durable body.
3. Write / credential tools remain unregistered and therefore keep the
   existing withhold behavior.
"""

from __future__ import annotations

import json

import pytest

from xihe_agent.adapters.checkpoint_safe_tools import (
    READ_TOOL_SCHEMAS,
    WITHHELD_TOOL_NAMES,
    schema_for_tool,
)
from xihe_agent.interfaces.tool import (
    CHECKPOINT_SAFE_OUTPUT_PREFIX,
    CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY,
    CHECKPOINT_SAFE_OUTPUT_SUFFIX,
    checkpoint_safe_output_for_tool,
)


def _roundtrip(tool: str, payload: dict) -> dict:
    projected, content = checkpoint_safe_output_for_tool(tool, payload)
    assert projected is not None and content is not None
    schema = schema_for_tool(tool)
    assert schema is not None
    assert schema.project_output(json.loads(content)) == projected
    return projected


def test_list_session_participants_is_registered_and_accepts_an_empty_roster() -> None:
    schema = schema_for_tool("list_session_participants")
    assert schema is not None
    assert _roundtrip("list_session_participants", {"status": "ok", "participants": []}) == {
        "status": "ok",
        "isError": False,
        "participants": [],
        "default_to": [],
    }


def test_list_session_participants_error_without_roster_still_projects() -> None:
    projected = _roundtrip(
        "list_session_participants",
        {
            "status": "error",
            "code": "HANDOFF_CLIENT_UNAVAILABLE",
            "message": "not wired",
        },
    )
    assert projected["status"] == "error"
    assert projected["participants"] == []
    assert projected["default_to"] == []


def test_roster_result_projects_only_named_fields() -> None:
    projected = _roundtrip(
        "list_session_participants",
        {
            "status": "ok",
            "participants": [
                {
                    "display_name": "Lead",
                    "kind": "AGENT",
                    "role": "PRIMARY",
                    "disabled": False,
                    "default_to": False,
                }
            ],
        },
    )
    assert projected["participants"][0]["display_name"] == "Lead"
    assert projected["default_to"] == []


def test_roster_participant_unknown_field_is_rejected_not_echoed() -> None:
    with pytest.raises(ValueError):
        schema_for_tool("list_session_participants").project_output(
            {
                "status": "ok",
                "isError": False,
                "participants": [
                    {
                        "display_name": "Lead",
                        "kind": "AGENT",
                        "role": "PRIMARY",
                        "disabled": False,
                        "default_to": False,
                        "participantId": "must-not-persist",
                    }
                ],
            }
        )


def test_roster_oversized_display_name_is_bounded_before_projection() -> None:
    oversized = "x" * 20_000
    projected, _content = checkpoint_safe_output_for_tool(
        "list_session_participants",
        {
            "status": "ok",
            "participants": [
                {
                    "display_name": oversized,
                    "kind": "AGENT",
                    "role": "PRIMARY",
                    "disabled": False,
                    "default_to": False,
                }
            ],
        },
    )
    assert projected is not None
    name = projected["participants"][0]["display_name"]
    assert len(name) <= 512
    assert "[truncated]" in name


def test_read_file_projects_plain_text_to_a_bounded_object() -> None:
    projected = _roundtrip("read_file", "line one\nline two\n")
    assert projected == {"status": "ok", "isError": False, "content": "line one\nline two\n"}


def test_read_file_oversized_text_is_rejected_by_the_schema_when_not_normalized() -> None:
    with pytest.raises(ValueError):
        schema_for_tool("read_file").project_output(
            {"status": "ok", "isError": False, "content": "x" * 5000}
        )


def test_file_info_projection_drops_unreviewed_fields() -> None:
    projected = _roundtrip(
        "get_file_info",
        {
            "name": "README.md",
            "path": "README.md",
            "is_dir": False,
            "is_symlink": False,
            "size": 12,
            "modified": "2026-12-11T00:00:00Z",
            "created": None,
            "owner": "must-not-persist",
        },
    )
    assert "owner" not in projected
    assert projected["name"] == "README.md"


def test_tool_search_prefix_is_stripped_and_results_are_bounded() -> None:
    body = {
        "query": "read",
        "total": 1,
        "results": [
            {
                "name": "read_file",
                "namespace": "core",
                "description": "Read a file",
                "risk": "low",
                "schemaFingerprint": "f" * 32,
                "inputSchema": {"type": "object", "properties": {"path": {"type": "string"}}},
            }
        ],
        "omitted": 0,
    }
    content = (
        "Tool search results (schemas are output, not a new tools[] declaration). "
        "Call a hidden tool through tool_call with its name, arguments and schemaFingerprint.\n"
        + json.dumps(body)
    )
    projected = _roundtrip("tool_search", content)
    assert projected["query"] == "read"
    assert projected["results"][0]["name"] == "read_file"
    assert json.loads(projected["results"][0]["inputSchemaJson"])["properties"]["path"]["type"] == "string"


def test_write_and_credential_tools_remain_withheld() -> None:
    for name in (
        "write_file",
        "edit_file",
        "apply_patch",
        "execute_command",
        "acquire_credential",
        "dispatch_agent_task",
    ):
        assert name in WITHHELD_TOOL_NAMES
        assert schema_for_tool(name) is None
        projected, content = checkpoint_safe_output_for_tool(name, "must-not-persist")
        assert projected is None and content is None


def test_every_registered_schema_has_an_explicit_version() -> None:
    for schema in READ_TOOL_SCHEMAS.values():
        assert schema.version == "xihe.read-tool-envelope.v1"


def test_safe_tool_message_matches_the_registered_schema() -> None:
    projected, content = checkpoint_safe_output_for_tool(
        "glob",
        {"matches": ["a.md", "b.md"]},
    )
    assert projected == {"status": "ok", "isError": False, "matches": ["a.md", "b.md"]}
    assert content == '{"isError":false,"matches":["a.md","b.md"],"status":"ok"}'


def test_prefixed_content_is_a_valid_checkpoint_safe_envelope() -> None:
    _projected, content = checkpoint_safe_output_for_tool("glob", {"matches": []})
    envelope = (
        CHECKPOINT_SAFE_OUTPUT_PREFIX
        + content
        + CHECKPOINT_SAFE_OUTPUT_SUFFIX
    )
    assert json.loads(
        envelope[len(CHECKPOINT_SAFE_OUTPUT_PREFIX):-len(CHECKPOINT_SAFE_OUTPUT_SUFFIX)]
    ) == {"status": "ok", "isError": False, "matches": []}
    assert CHECKPOINT_SAFE_OUTPUT_SCHEMA_KEY not in envelope  # metadata lives on the ToolMessage

