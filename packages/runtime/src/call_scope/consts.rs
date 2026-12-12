/// Filesystem tools receive one root: the most specific root that contains the
/// target. Paths outside the frozen set fail closed with no implicit root.
pub const FILE_TARGET_TOOLS: &[&str] = &[
    "read_file",
    "read_file_range",
    "list_directory",
    "glob",
    "grep",
    "get_file_info",
    "watch_directory",
    "extract_pdf_text",
    "write_file",
    "edit_file",
    "apply_patch",
    "delete_file",
    "delete_directory",
    "mkdir",
    "move_file",
    "copy_file",
];

/// Command faces: the command string is not a path, so only an explicit `cwd`
/// can narrow the call. Absence of `cwd` stays `run-default`.
pub const CWD_NARROWED_TOOLS: &[&str] = &[
    "execute_command",
    "start_background_process",
    "terminal_start",
];
