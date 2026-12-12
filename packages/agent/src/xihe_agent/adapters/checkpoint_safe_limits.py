"""Frozen bounds and tool-name registries for checkpoint-safe read tools.

These numbers are the contract shared by the schemas (``checkpoint_safe_schemas``),
the projections (``checkpoint_safe_projections``) and the entry point
(``checkpoint_safe_tools``): a projection never returns a value its schema would
reject. Keep them here, in the lowest module of the group, so neither of the two
upper modules has to import the other.
"""

from __future__ import annotations

SCHEMA_VERSION = "xihe.read-tool-envelope.v1"

# Frozen bounds. 4096 characters is the existing model-preview budget; keeping
# the durable field at or below it means a persisted read is never larger than
# what the current turn already carries.
MAX_TEXT_CHARS = 4096
MAX_ID_CHARS = 512
MAX_PATH_CHARS = 1024
MAX_NAME_CHARS = 512
MAX_ENTRIES = 256
MAX_MATCHES = 256
MAX_PARTICIPANTS = 256
MAX_SEARCH_RESULTS = 20
MAX_REQUIRED_CHARS = 128

READ_TOOL_NAMES = frozenset(
    {
        "list_session_participants",
        "read_file",
        "read_file_range",
        "list_directory",
        "grep",
        "glob",
        "get_file_info",
        "tool_search",
    }
)

# Explicitly withheld. The rejection list is part of the contract: adding a
# write tool here without a reviewed schema would hand it arbitrary durable
# output. This list is also asserted by tests.
WITHHELD_TOOL_NAMES = frozenset(
    {
        "write_file",
        "edit_file",
        "apply_patch",
        "delete_file",
        "delete_directory",
        "move_file",
        "copy_file",
        "mkdir",
        "execute_command",
        "start_background_process",
        "acquire_credential",
        "spawn_agent",
        "dispatch_agent_task",
    }
)
