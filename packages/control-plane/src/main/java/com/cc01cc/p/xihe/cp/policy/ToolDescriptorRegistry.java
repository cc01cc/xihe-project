package com.cc01cc.p.xihe.cp.policy;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * task-1857: the real built-in tool census and its configurable parameter schema.
 *
 * <p>Tool names come from {@link ToolFaceRegistry#knownTools()}, the same registry that classifies
 * real Runtime/CP tool calls. This class does not invent tools. Parameter schemas list only knobs
 * the tool implementation actually reads; required call arguments (path, command, ...) stay in the
 * MCP input schema and are deliberately not configurable defaults.</p>
 *
 * <p>Source is only {@code RUNTIME} or {@code MCP}. CP-owned tools (spawn_agent, team_task_*,
 * scratchpad_*, ...) are not Runtime handler tools and are excluded here; MCP tools are
 * materialized from live aliases, not fabricated in this static registry.</p>
 */
public final class ToolDescriptorRegistry {

    public static final String LEVEL_INSTANCE = "instance";
    public static final String LEVEL_WORKSPACE = "workspace";
    public static final String LEVEL_SESSION = "session";
    public static final String SOURCE_RUNTIME = ToolDescriptorEntity.SOURCE_RUNTIME;
    public static final String SOURCE_MCP = ToolDescriptorEntity.SOURCE_MCP;

    /** A descriptor ready to be persisted. JSON fields are canonical marshalled values. */
    public record Descriptor(
            String id,
            String displayName,
            String description,
            String source,
            String parameterSchema,
            String instanceDefaults,
            String hardBounds,
            List<String> configurableLevels,
            String capabilityAtom,
            boolean enabled) {
    }

    private record Param(
            String name,
            String title,
            String description,
            String type,
            Long min,
            Long max,
            Object instanceDefault,
            Set<String> allowed,
            boolean workspaceConfigurable,
            boolean sessionConfigurable,
            String unit) {
    }

    private record Spec(
            String id,
            String description,
            String capabilityAtom,
            List<String> configurableLevels,
            List<Param> params) {
    }

    private static final List<String> ALL_LEVELS =
            List.of(LEVEL_INSTANCE, LEVEL_WORKSPACE, LEVEL_SESSION);
    private static final List<String> INSTANCE_WORKSPACE =
            List.of(LEVEL_INSTANCE, LEVEL_WORKSPACE);
    private static final Set<String> WEB_FETCH_FORMATS = Set.of("text", "html", "markdown");
    private static final Set<String> OUTPUT_STREAMS = Set.of("stdout", "stderr");
    /** Mirrors ToolTimeoutPolicy: synchronous tool budget is capped at 30 s by product ruling. */
    private static final long TOOL_TIMEOUT_DEFAULT_SECONDS = 30L;
    private static final long TOOL_TIMEOUT_MAX_SECONDS = 30L;
    /** The same real face table used by policy; only its instance API can enumerate tools. */
    private static final ToolFaceRegistry BUILTIN_FACES = new ToolFaceRegistry();

    private static final Set<String> CP_OWNED_TOOLS = Set.of(
            "spawn_agent", "acquire_credential", "skill_read",
            "git_status", "git_diff", "git_log",
            "team_task_create", "team_task_list", "team_task_get", "team_task_update",
            "scratchpad_create", "scratchpad_append", "scratchpad_import", "scratchpad_replace_range",
            "scratchpad_clear", "scratchpad_read", "scratchpad_overview");

    private ToolDescriptorRegistry() {
    }

    public static List<Descriptor> builtins(ObjectMapper json) {
        return builtinSpecs().stream()
                .sorted(Comparator.comparing(Spec::id))
                .map(spec -> encode(json, spec))
                .toList();
    }

    /** The static built-in descriptor for one tool id, or {@code null} for a non-built-in. */
    public static Descriptor builtin(ObjectMapper json, String toolId) {
        return builtinSpecs().stream()
                .filter(spec -> toolId.equals(spec.id()))
                .findFirst()
                .map(spec -> encode(json, spec))
                .orElse(null);
    }

    /** A live MCP alias is a real discovered tool; its parameter schema is not retained by CP. */
    public static Descriptor mcp(ObjectMapper json, String toolId) {
        return new Descriptor(toolId, toolId, "MCP tool discovered from a bound server.",
                SOURCE_MCP, "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}",
                "{}", "{}", List.of(), "action:read", true);
    }

    private static Descriptor encode(ObjectMapper json, Spec spec) {
        List<Param> params = spec.params();
        ObjectNode defaults = json.createObjectNode();
        ObjectNode bounds = json.createObjectNode();
        for (Param param : params) {
            if (param.instanceDefault() != null) {
                defaults.set(param.name(), json.valueToTree(param.instanceDefault()));
            }
            ObjectNode bound = bounds.putObject(param.name());
            if (param.min() != null) {
                bound.put("min", param.min());
            }
            if (param.max() != null) {
                bound.put("max", param.max());
            }
            if (!param.allowed().isEmpty()) {
                ArrayNode allowed = bound.putArray("allowed");
                new TreeSet<>(param.allowed()).forEach(allowed::add);
            }
            bound.put("workspaceConfigurable", param.workspaceConfigurable());
            bound.put("sessionConfigurable", param.sessionConfigurable());
            if (param.unit() != null) {
                bound.put("unit", param.unit());
            }
        }
        return new Descriptor(spec.id(), spec.id(), spec.description(), SOURCE_RUNTIME,
                write(json, parameters(json, params)),
                write(json, defaults), write(json, bounds),
                spec.configurableLevels(), spec.capabilityAtom(), true);
    }

    private static ObjectNode parameters(ObjectMapper json, List<Param> params) {
        ObjectNode schema = json.createObjectNode();
        schema.put("type", "object");
        schema.put("additionalProperties", false);
        ObjectNode properties = schema.putObject("properties");
        for (Param param : params) {
            ObjectNode property = properties.putObject(param.name());
            property.put("type", param.type());
            property.put("title", param.title());
            property.put("description", param.description());
            if (param.min() != null) {
                property.put("minimum", param.min());
            }
            if (param.max() != null) {
                property.put("maximum", param.max());
            }
            if (!param.allowed().isEmpty()) {
                ArrayNode allowed = property.putArray("enum");
                new TreeSet<>(param.allowed()).forEach(allowed::add);
            }
            if (param.unit() != null) {
                property.put("x-unit", param.unit());
            }
            property.put("x-workspace-configurable", param.workspaceConfigurable());
            property.put("x-session-configurable", param.sessionConfigurable());
        }
        return schema;
    }

    private static String write(ObjectMapper json, ObjectNode node) {
        try {
            return json.writeValueAsString(node);
        } catch (tools.jackson.core.JacksonException invalid) {
            throw new IllegalArgumentException("Tool descriptor cannot be encoded", invalid);
        }
    }

    private static Param integer(String name, String title, String description,
                                 long min, long max, Long instanceDefault, String unit,
                                 boolean workspaceConfigurable, boolean sessionConfigurable) {
        return new Param(name, title, description, "integer", min, max,
                instanceDefault, Set.of(), workspaceConfigurable, sessionConfigurable, unit);
    }

    private static Param string(String name, String title, String description,
                                Set<String> allowed, String instanceDefault,
                                boolean workspaceConfigurable, boolean sessionConfigurable) {
        return new Param(name, title, description, "string", null, null,
                instanceDefault, allowed, workspaceConfigurable, sessionConfigurable, null);
    }

    private static List<Spec> builtinSpecs() {
        List<Spec> specs = new ArrayList<>();
        Spec readFile = descriptorSpec("read_file", "Read file content from the workspace.", ToolFaceRegistry.ACTION_READ);
        specs.add(readFile);
        Spec writeFile = descriptorSpec("write_file", "Write file content into the workspace.", ToolFaceRegistry.ACTION_WRITE);
        specs.add(writeFile);

        specs.add(new Spec("execute_command",
                "Run a foreground shell command in the workspace sandbox.",
                ToolFaceRegistry.ACTION_EXEC, ALL_LEVELS, List.of(
                        integer("timeout", "Timeout seconds", "Synchronous command budget.",
                                1, TOOL_TIMEOUT_MAX_SECONDS,
                                TOOL_TIMEOUT_DEFAULT_SECONDS, "s", true, true),
                        integer("truncate_limit", "Preview bytes",
                                "Maximum inline output preview bytes.",
                                1, 4096, 4096L, "B", true, true))));
        specs.add(new Spec("start_background_process",
                "Start a long-running background command and return a jobId.",
                ToolFaceRegistry.ACTION_EXEC, INSTANCE_WORKSPACE, List.of(
                        integer("timeout", "Job timeout seconds", "Background job limit.",
                                1, 3600, 60L, "s", true, false))));
        specs.add(new Spec("web_fetch",
                "Fetch a URL and return text or markdown. Runtime enforces public HTTPS and no redirects.",
                ToolFaceRegistry.ACTION_NETWORK, ALL_LEVELS, List.of(
                        integer("timeout", "Timeout seconds", "Fetch budget.",
                                1, 30, 30L, "s", true, true),
                        string("format", "Output format", "text, html or markdown.",
                                WEB_FETCH_FORMATS, "markdown", true, true))));

        for (String browser : List.of("browser_navigate", "browser_snapshot", "browser_click",
                "browser_take_screenshot")) {
            specs.add(new Spec(browser, "Built-in host browser tool.", ToolFaceRegistry.ACTION_NETWORK,
                    INSTANCE_WORKSPACE, List.of(
                            integer("timeout", "Timeout seconds", "Browser call budget.",
                                    1, 30, 30L, "s", true, false))));
        }

        specs.add(new Spec("read_command_output",
                "Read retained background output by artifact id.",
                ToolFaceRegistry.ACTION_READ, ALL_LEVELS, List.of(
                        integer("limit", "Page size", "Maximum bytes returned in one page.",
                                1, 1_048_576, 65_536L, "B", true, true),
                        string("stream", "Output stream", "stdout or stderr.",
                                OUTPUT_STREAMS, "stdout", true, true))));

        for (String terminal : List.of("terminal_start", "terminal_write", "terminal_read",
                "terminal_resize", "terminal_close", "terminal_wait")) {
            specs.add(new Spec(terminal, "Interactive MXC PTY tool.", ToolFaceRegistry.ACTION_EXEC,
                    INSTANCE_WORKSPACE, List.of(
                            integer("waitMs", "Wait milliseconds", "Bounded terminal wait.",
                                    1, 30_000, 500L, "ms", true, false))));
        }

        for (String tool : new TreeSet<>(BUILTIN_FACES.knownTools())) {
            if (CP_OWNED_TOOLS.contains(tool) || has(specs, tool)) {
                continue;
            }
            specs.add(descriptorSpec(tool, "Built-in Runtime tool.",
                    BUILTIN_FACES.faceOf(tool).actionClass()));
        }
        return specs;
    }

    private static Spec descriptorSpec(String id, String description, String actionClass) {
        return new Spec(id, description, "action:" + actionClass, List.of(), List.of());
    }

    private static boolean has(List<Spec> specs, String toolId) {
        return specs.stream().anyMatch(spec -> toolId.equals(spec.id()));
    }
}
