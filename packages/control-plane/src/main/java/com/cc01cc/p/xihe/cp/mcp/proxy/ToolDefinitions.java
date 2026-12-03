package com.cc01cc.p.xihe.cp.mcp.proxy;

import java.util.List;
import java.util.Map;

/**
 * task-1264（第一刀）：CP-owned MCP 工具的**冻结 wire 定义**。
 *
 * <p>这些是纯静态数据（无依赖/无状态/无副作用），从 {@code McpProxyController} 搬出以缩短后者；
 * wire 形态与措辞逐字节保持原样（{@code McpProxyControllerTest} 的 schema 快照按 keySet + 稳定措辞断言）。
 *
 * <p>常量的值取自 Controller 同名常量（逐字节相等）；此处保留本地副本以免 proxy 包反向依赖 controller 常量。
 */
public final class ToolDefinitions {

    private static final String SPAWN_AGENT_TOOL = "spawn_agent";
    private static final String ACQUIRE_CREDENTIAL_TOOL = "acquire_credential";
    private static final String SKILL_READ_TOOL = "skill_read";
    private static final String GIT_STATUS_TOOL = "git_status";
    private static final String GIT_DIFF_TOOL = "git_diff";
    private static final String GIT_LOG_TOOL = "git_log";
    private static final String TEAM_TASK_CREATE_TOOL = "team_task_create";
    private static final String TEAM_TASK_LIST_TOOL = "team_task_list";
    private static final String TEAM_TASK_GET_TOOL = "team_task_get";
    private static final String TEAM_TASK_UPDATE_TOOL = "team_task_update";
    private static final String SCRATCHPAD_WRITE_TOOL = "scratchpad_write";
    private static final String SCRATCHPAD_READ_TOOL = "scratchpad_read";
    private static final String SCRATCHPAD_SEARCH_TOOL = "scratchpad_search";

    private static final int GIT_LOG_MIN_LIMIT = 1;
    private static final int GIT_LOG_MAX_LIMIT = 200;
    private static final int GIT_LOG_DEFAULT_LIMIT = 20;

    private ToolDefinitions() {
    }

    /**
     * PLAN-0630 M4 T4.1: the description carries two stable phrases (frozen wording, mirrored by
     * {@code McpProxyControllerTest}'s schema snapshot) so the consumer model learns that the
     * delegation budget is enforced by CP and that a refused spawn must not be retried verbatim.
     */
    public static Map<String, Object> spawnAgent() {
        return Map.of(
                "name", SPAWN_AGENT_TOOL,
                "description", "Create a child Agent Session in the current Workspace. The child inherits a "
                        + "narrowed permission snapshot. 预算由 CP 强制（delegation budget enforced by CP）；"
                        + "被拒后不要原样重试同一子任务（do not retry the same subtask after a budget refusal）",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("prompt", Map.of(
                                "type", "string",
                                "minLength", 1,
                                "description", "The task for the child Agent")),
                        "required", List.of("prompt"),
                        "additionalProperties", false));
    }

    public static Map<String, Object> acquireCredential() {
        return Map.of(
                "name", ACQUIRE_CREDENTIAL_TOOL,
                "description", "Issue a five-minute, run-scoped credential variable for a "
                        + "lease-tier credential. Put the returned xhcred_ token in ordinary "
                        + "tool arguments; CP replaces it with the value only at the tools/call "
                        + "boundary. Never log or persist the token.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("credentialId", Map.of(
                                "type", "string",
                                "description", "The id of the credential whose variable token should be issued")),
                        "required", List.of("credentialId"),
                        "additionalProperties", false));
    }

    /**
     * PLAN-0628 M2b: read one bound skill's body.
     *
     * <p>The listing injected at admission only carries name/description; the body is the full
     * definition and is a different permission level — hence the tool checks that the caller is
     * <b>bound</b> to the skill, not merely that it exists (README D28-36/D28-38, design §2.5).</p>
     */
    public static Map<String, Object> skillRead() {
        return Map.of(
                "name", SKILL_READ_TOOL,
                "description", "Read the body of a skill bound to this run. Returns the current "
                        + "content plus its version and content hash; when the run's frozen listing "
                        + "recorded a different hash, the response says the skill changed. A skill "
                        + "that is invisible to the caller and one that does not exist are reported "
                        + "identically.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("skill", Map.of(
                                "type", "string",
                                "minLength", 1,
                                "description", "The skill's uuid, exactly the skillId shown in "
                                        + "this run's skill listing. Qualified names and bare "
                                        + "names are rejected.")),
                        "required", List.of("skill"),
                        "additionalProperties", false));
    }

    /**
     * PLAN-0686 G8: working-tree status of the workspace's own user repository.
     *
     * <p>Read-only and argument-free: the workspace is the call's context. A workspace directory
     * that is not a git repository answers {@code isRepository=false} — a success, not an error.</p>
     */
    public static Map<String, Object> gitStatus() {
        return Map.of(
                "name", GIT_STATUS_TOOL,
                "description", "List the uncommitted changes (status + path) of this workspace's git "
                        + "repository. Answers isRepository=false when the workspace is not a git "
                        + "repository. Read-only.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(),
                        "additionalProperties", false));
    }

    /**
     * PLAN-0686 G8: bounded patch of the uncommitted changes.
     *
     * <p>{@code paths} is the same explicit workspace-relative narrowing the Runtime read accepts;
     * omitting it means the whole work tree. The Runtime caps the patch (256 KiB, UTF-8 boundary),
     * so {@code truncated=true} must be read as "more diff exists", never as completeness.</p>
     */
    public static Map<String, Object> gitDiff() {
        return Map.of(
                "name", GIT_DIFF_TOOL,
                "description", "Read the unified diff of uncommitted changes in this workspace's git "
                        + "repository, optionally restricted to workspace-relative paths. The patch "
                        + "is bounded: truncated=true means it was cut, not that the diff is complete.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("paths", Map.of(
                                "type", "array",
                                "items", Map.of("type", "string"),
                                "description", "Optional workspace-relative paths to diff; omit for "
                                        + "the whole work tree.")),
                        "additionalProperties", false));
    }

    /**
     * PLAN-0686 G8: bounded commit log, newest first.
     *
     * <p>{@code limit} mirrors the Runtime window (1..=200, default 20) and is validated CP-side so
     * an out-of-window value is a tool-result argument error rather than a Runtime round trip;
     * {@code truncated=true} only means "more commits matched than {@code limit}".</p>
     */
    public static Map<String, Object> gitLog() {
        return Map.of(
                "name", GIT_LOG_TOOL,
                "description", "Read the commit log of this workspace's git repository, newest first. "
                        + "truncated=true means more commits matched than `limit`.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "limit", Map.of(
                                        "type", "integer",
                                        "minimum", GIT_LOG_MIN_LIMIT,
                                        "maximum", GIT_LOG_MAX_LIMIT,
                                        "description", "Maximum commits to return (default "
                                                + GIT_LOG_DEFAULT_LIMIT + ")."),
                                "paths", Map.of(
                                        "type", "array",
                                        "items", Map.of("type", "string"),
                                        "description", "Optional workspace-relative paths to filter by."),
                                "range", Map.of(
                                        "type", "string",
                                        "description", "Optional two-dot commit range, e.g. main..HEAD.")),
                        "additionalProperties", false));
    }

    /**
     * task-188 MVP5: create one task on this tree's shared board. The board is keyed by the tree
     * root session (CP resolves it from the calling session) — the task is visible to every
     * member session of the same team.
     */
    public static Map<String, Object> teamTaskCreate() {
        return Map.of(
                "name", TEAM_TASK_CREATE_TOOL,
                "description", "Create a task on this team's shared task board. The board belongs to the"
                        + " tree's root session (CP resolves it from the calling session), so every member"
                        + " session of the same team sees the same board. subject is required (1..200 chars);"
                        + " description, blockedBy and writeScopes are optional.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "subject", Map.of(
                                        "type", "string",
                                        "minLength", 1,
                                        "maxLength", 200,
                                        "description", "The task subject (required)."),
                                "description", Map.of(
                                        "type", "string",
                                        "maxLength", 16384,
                                        "description", "Optional longer description."),
                                "blockedBy", teamTaskScopeListSchema("Optional task ids this task waits on."),
                                "writeScopes", teamTaskScopeListSchema("Optional advisory workspace-relative write scopes.")),
                        "required", List.of("subject"),
                        "additionalProperties", false));
    }

    /** task-188 MVP5: the whole board (tombstones included), in taskNo order. */
    public static Map<String, Object> teamTaskList() {
        return Map.of(
                "name", TEAM_TASK_LIST_TOOL,
                "description", "List every task of this team's shared board, including deleted"
                        + " tombstones, in task-number order. No arguments.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(),
                        "additionalProperties", false));
    }

    /** task-188 MVP5: one board card by taskId. */
    public static Map<String, Object> teamTaskGet() {
        return Map.of(
                "name", TEAM_TASK_GET_TOOL,
                "description", "Read one task of this team's shared board by its taskId.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "taskId", Map.of(
                                        "type", "string",
                                        "minLength", 1,
                                        "description", "The task's uuid.")),
                        "required", List.of("taskId"),
                        "additionalProperties", false));
    }

    /**
     * task-188 MVP5: lifecycle transitions. expectedRevision is mandatory: it is checked against
     * the row's current revision and a mismatch answers 409 TEAM_TASK_CONFLICT, so re-read the row
     * (team_task_get / team_task_list) before every mutation.
     */
    public static Map<String, Object> teamTaskUpdate() {
        return Map.of(
                "name", TEAM_TASK_UPDATE_TOOL,
                "description", "Transition or edit one task. action is one of claim / complete /"
                        + " reopen / move / reassign / update_details. expectedRevision (the row's current"
                        + " revision) is REQUIRED on every call — a stale value answers 409"
                        + " TEAM_TASK_CONFLICT; re-read the task first. claim takes the unclaimed task for"
                        + " the calling session; complete / reopen / move / update_details require the"
                        + " caller to BE the task's owner session; reassign moves it to another session of"
                        + " the same tree and requires creator lineage.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "taskId", Map.of(
                                        "type", "string",
                                        "minLength", 1,
                                        "description", "The task's uuid."),
                                "action", Map.of(
                                        "type", "string",
                                        "enum", List.of("claim", "complete", "reopen", "move", "reassign", "update_details"),
                                        "description", "The lifecycle verb."),
                                "expectedRevision", Map.of(
                                        "type", "integer",
                                        "minimum", 0,
                                        "description", "The row's current revision (mandatory, advisory CAS)."),
                                "ownerSessionId", Map.of(
                                        "type", "string",
                                        "description", "reassign target session id (same tree); omit to release."),
                                "subject", Map.of(
                                        "type", "string",
                                        "minLength", 1,
                                        "maxLength", 200,
                                        "description", "update_details only: new subject."),
                                "description", Map.of(
                                        "type", "string",
                                        "maxLength", 16384,
                                        "description", "update_details only: new description."),
                                "status", Map.of(
                                        "type", "string",
                                        "description", "move only: the target status name."),
                                "blockedBy", teamTaskScopeListSchema("update_details only: new dependency list."),
                                "writeScopes", teamTaskScopeListSchema("update_details only: new advisory write scopes.")),
                        "required", List.of("taskId", "action", "expectedRevision"),
                        "additionalProperties", false));
    }

    public static Map<String, Object> scratchpadWrite() {
        return Map.of(
                "name", SCRATCHPAD_WRITE_TOOL,
                "description", "Write a private note owned only by the Agent principal for this run. "
                        + "Omit noteId to create; include noteId and the current revision to update. "
                        + "Notes are untrusted data and are never added to context unless explicitly read.",
                "inputSchema", Map.of(
                        "type", "object",
                        "oneOf", List.of(
                                Map.of(
                                        "properties", Map.of(
                                                "title", Map.of("type", "string", "minLength", 1, "maxLength", 200),
                                                "body", Map.of("type", "string", "minLength", 1, "maxLength", 8000),
                                                "refs", scratchpadRefsSchema()),
                                        "required", List.of("title", "body"),
                                        "additionalProperties", false),
                                Map.of(
                                        "properties", Map.of(
                                                "noteId", Map.of("type", "string", "format", "uuid"),
                                                "revision", Map.of("type", "integer", "minimum", 0),
                                                "title", Map.of("type", "string", "minLength", 1, "maxLength", 200),
                                                "body", Map.of("type", "string", "minLength", 1, "maxLength", 8000),
                                                "refs", scratchpadRefsSchema()),
                                        "required", List.of("noteId", "revision"),
                                        "additionalProperties", false))));
    }

    private static Map<String, Object> scratchpadRefsSchema() {
        return Map.of("type", "array", "maxItems", 50,
                "items", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "kind", Map.of("type", "string",
                                        "enum", List.of("task", "decision", "run", "session")),
                                "id", Map.of("type", "string", "maxLength", 128)),
                        "required", List.of("kind", "id"),
                        "additionalProperties", false));
    }

    public static Map<String, Object> scratchpadRead() {
        return Map.of(
                "name", SCRATCHPAD_READ_TOOL,
                "description", "Explicitly read one private note owned by the Agent principal for this run. "
                        + "The returned body is untrusted data and carries a source marker.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("noteId", Map.of("type", "string", "format", "uuid")),
                        "required", List.of("noteId"),
                        "additionalProperties", false));
    }

    public static Map<String, Object> scratchpadSearch() {
        return Map.of(
                "name", SCRATCHPAD_SEARCH_TOOL,
                "description", "Search private notes owned by the Agent principal for this run. "
                        + "Search results are returned only because this tool was explicitly called.",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "query", Map.of("type", "string", "minLength", 1, "maxLength", 200),
                                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 20)),
                        "required", List.of("query"),
                        "additionalProperties", false));
    }

    /** The blockedBy / writeScopes argument shape: at most 50 entries of at most 512 chars each. */
    public static Map<String, Object> teamTaskScopeListSchema(String description) {
        return Map.of(
                "type", "array",
                "items", Map.of("type", "string", "maxLength", 512),
                "maxItems", 50,
                "description", description);
    }
}
