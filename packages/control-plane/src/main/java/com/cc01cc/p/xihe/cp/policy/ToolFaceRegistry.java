package com.cc01cc.p.xihe.cp.policy;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public class ToolFaceRegistry {
    public record Face(String actionClass, ToolShape shape) {}
    public static final String ACTION_READ = "read";
    public static final String ACTION_WRITE = "write";
    public static final String ACTION_DELETE = "delete";
    public static final String ACTION_EXEC = "exec";
    public static final String ACTION_NETWORK = "network";
    public static final String ACTION_CREDENTIAL_USE = "credential_use";
    public static final String ACTION_CREDENTIAL_REVEAL = "credential_reveal";
    public static final String ACTION_CREDENTIAL_MANAGE = "credential_manage";
    public static final String ACTION_CREATE_ACCOUNT = "CREATE_ACCOUNT";
    public static final String ACTION_CREATE_TEMPLATE = "CREATE_TEMPLATE";
    public static final String ACTION_MANAGE_WORKSPACE_AGENTS = "MANAGE_WORKSPACE_AGENTS";
    public static final String ACTION_SPAWN_AGENT = "SPAWN_AGENT";
    public static final String ACTION_CLONE = "clone";
    public static final String ACTION_CREATE_SCHEDULED_TASK = "CREATE_SCHEDULED_TASK";
    public static final String ACTION_MANAGE_SCHEDULED_TASK = "MANAGE_SCHEDULED_TASK";
    public static final String ACTION_MANAGE_ROLES = "MANAGE_ROLES";
    public static final String ACTION_GRANT_ANY_ATOM = "GRANT_ANY_ATOM";
    public static final String ACTION_CREATE_OWN_AGENT = "CREATE_OWN_AGENT";
    public static final String ACTION_AGENT_OWNER_READ = "AGENT_OWNER_READ";
    public static final String ACTION_AGENT_GOVERNANCE_READ = "AGENT_GOVERNANCE_READ";
    public static final String ACTION_AGENT_OWNER_CONFIGURE = "AGENT_OWNER_CONFIGURE";
    public static final String ACTION_AGENT_CONFIGURE = "AGENT_CONFIGURE";
    public static final String ACTION_AGENT_OWNER_STOP = "AGENT_OWNER_STOP";
    public static final String ACTION_AGENT_LIFECYCLE_MANAGE = "AGENT_LIFECYCLE_MANAGE";
    public static final String ACTION_AGENT_OWNER_TRANSFER = "AGENT_OWNER_TRANSFER";
    public static final String ACTION_AGENT_OWNER_BREAK_GLASS = "AGENT_OWNER_BREAK_GLASS";
    public static final String ACTION_MEMORY_WRITE = "MEMORY_WRITE";
    public static final String ACTION_MEMORY_WRITE_SELF = "MEMORY_WRITE_SELF";
    public static final String ACTION_MANAGE_AGENT_PRINCIPALS = "MANAGE_AGENT_PRINCIPALS";
    public static final String ACTION_MANAGE_WORKSPACE_MEMBERS = "MANAGE_WORKSPACE_MEMBERS";
    public static final String ACTION_READ_INSTANCE_CONTENT = "READ_INSTANCE_CONTENT";
    public static final String ACTION_WRITE_INSTANCE_CONTENT = "WRITE_INSTANCE_CONTENT";
    public static final String ACTION_VIEW_SECRET_CONTENT = "VIEW_SECRET_CONTENT";
    public static final String ACTION_MANAGE_SKILL_LIBRARY = "MANAGE_SKILL_LIBRARY";
    public static final String ACTION_MANAGE_PERSONAL_SKILLS = "MANAGE_PERSONAL_SKILLS";
    public static final String ACTION_MANAGE_PROVIDER_CONNECTIONS = "MANAGE_PROVIDER_CONNECTIONS";
    public static final String ACTION_USE_WORKSPACE_RUNTIME = "USE_WORKSPACE_RUNTIME";
    public static final String ACTION_MANAGE_WORKSPACE_RUNTIME = "MANAGE_WORKSPACE_RUNTIME";
    public static final String ACTION_MANAGE_WORKSPACE_POLICY = "MANAGE_WORKSPACE_POLICY";
    public static final String ACTION_TEAM_TASK_MANAGE = "TEAM_TASK_MANAGE";
    public static final String ACTION_SESSION_PERMISSION_CONFIGURE = "session:permission:configure";
    public static final String ACTION_MANAGE_SESSION_CONFIG = "MANAGE_SESSION_CONFIG";
    public static final String ACTION_ANNOUNCEMENT_PUBLISH = "ANNOUNCEMENT_PUBLISH";
    public static final String ACTION_DECISION_PROPOSE = "DECISION_PROPOSE";
    public static final String ACTION_DECISION_EFFECTIVE = "DECISION_EFFECTIVE";
    public static final String ACTION_WORKSPACE_TASK_MANAGE = "WORKSPACE_TASK_MANAGE";
    public static final String ACTION_CALENDAR_WRITE = "CALENDAR_WRITE";
    public static final String ACTION_SCRATCHPAD_SELF_MANAGE = "scratchpad.self_manage";
    public static final String ACTION_SCRATCHPAD_ADMIN_READ = "scratchpad.admin_read";
    public static final String ACTION_HARNESS_HISTORY_SEARCH = "harness_history.search";
    public static final String ACTION_HARNESS_HISTORY_READ = "harness_history.read";
    public static final String ACTION_AUTOMATION_SELF_MANAGE = "AUTOMATION_SELF_MANAGE";
    public static final String ACTION_AUTOMATION_MANAGE = "AUTOMATION_MANAGE";
    public static final String ACTION_APPROVE = "approve";
    public static final String ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG = "MANAGE_WORKSPACE_DEFAULT_CONFIG";
    public static final String ACTION_WRITE_WORKSPACE_CONTENT = "WRITE_WORKSPACE_CONTENT";
    public static final String ACTION_MANAGE_WORKSPACE_MCP = "MANAGE_WORKSPACE_MCP";
    public static final String ACTION_PLUGIN_MANAGE = "PLUGIN_MANAGE";
    public static final String ACTION_PLUGIN_BIND = "PLUGIN_BIND";
    public static final String ACTION_PLUGIN_INVOKE = "PLUGIN_INVOKE";
    public static final String ACTION_PLUGIN_DATA = "PLUGIN_DATA";
    public static final String ACTION_MANAGE_ORG_UNITS = "MANAGE_ORG_UNITS";
    public static final String ACTION_MANAGE_ORG_UNIT_MEMBERS = "MANAGE_ORG_UNIT_MEMBERS";
    public static final String ACTION_READ_ORG_UNIT_MEMBERS = "READ_ORG_UNIT_MEMBERS";
    public static final String CREDENTIAL_ACTION_PREFIX = "credential_";
    public static final String CREDENTIAL_RESOURCE_PREFIX = ResourceNamespaces.CREDENTIAL_PREFIX;
    public static final String CREDENTIAL_RESOURCE_WILDCARD = ResourceNamespaces.CREDENTIAL_WILDCARD;
    public static final String SKILL_RESOURCE_PREFIX = ResourceNamespaces.SKILL_PREFIX;
    private static final Set<String> READ_TOOLS = Set.of(
            "read_file", "read_file_range", "list_directory", "glob", "grep",
            "get_file_info", "watch_directory", "extract_pdf_text",
            "read_command_output", "list_background_processes", "get_background_process",
            "skill_read",
            "git_status", "git_diff", "git_log");
    private static final Set<String> WRITE_TOOLS = Set.of(
            "write_file", "edit_file", "copy_file", "mkdir", "apply_patch");
    private static final Set<String> DELETE_TOOLS = Set.of(
            "delete_file", "delete_directory", "move_file");
    private static final Map<String, List<String>> EXTRA_ACTION_CLASSES = Map.of(
            "move_file", List.of(ACTION_WRITE));
    private static final Set<String> EXEC_TOOLS = Set.of(
            "execute_command", "start_background_process", "cancel_background_process",
            "terminal_start", "terminal_write", "terminal_read", "terminal_resize",
            "terminal_close", "terminal_wait");
    private static final Set<String> NETWORK_TOOLS = Set.of("web_fetch");
    private static final Set<String> BROWSER_TOOLS = Set.of(
            "browser_navigate", "browser_snapshot", "browser_click", "browser_take_screenshot");
    public static boolean isBrowserTool(String toolName) {
        return toolName != null && BROWSER_TOOLS.contains(toolName);
    }
    public static Set<String> browserTools() {
        return BROWSER_TOOLS;
    }
    public static final Set<String> PROTECTED_WRITE_FILENAMES = Set.of("AGENTS.md");
    private static final java.util.List<String> PROTECTED_WRITE_PATTERNS = java.util.List.of(
            "agents.md", "**/agents.md");
    public static boolean mutatesProtectedFile(java.util.List<String> resources) {
        if (resources == null || resources.isEmpty()) {
            return false;
        }
        for (String resource : resources) {
            if (resource == null || resource.isBlank()) {
                continue;
            }
            if (!ResourceNamespaces.isPathResource(resource)) {
                continue;
            }
            String normalized = resource.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
            while (normalized.startsWith("./")) {
                normalized = normalized.substring(2);
            }
            for (String pattern : PROTECTED_WRITE_PATTERNS) {
                if (LayeredPolicyResolver.matches(pattern, normalized, ToolShape.STRUCTURED)) {
                    return true;
                }
            }
        }
        return false;
    }
    private final Map<String, Face> faces;
    private final Map<String, List<String>> extraActionClasses;
    public ToolFaceRegistry() {
        this(Map.of());
    }
    public ToolFaceRegistry(Map<String, Face> extraFaces) {
        var builder = new java.util.HashMap<String, Face>();
        READ_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_READ, ToolShape.STRUCTURED)));
        WRITE_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_WRITE, ToolShape.STRUCTURED)));
        DELETE_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_DELETE, ToolShape.STRUCTURED)));
        NETWORK_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_NETWORK, ToolShape.STRUCTURED)));
        BROWSER_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_NETWORK, ToolShape.STRUCTURED)));
        EXEC_TOOLS.forEach(tool -> builder.put(tool, new Face(ACTION_EXEC, ToolShape.INTERPRETER)));
        builder.put("spawn_agent", new Face(ACTION_SPAWN_AGENT, ToolShape.STRUCTURED));
        builder.put("team_task_create", new Face(ACTION_TEAM_TASK_MANAGE, ToolShape.STRUCTURED));
        builder.put("team_task_list", new Face(ACTION_TEAM_TASK_MANAGE, ToolShape.STRUCTURED));
        builder.put("team_task_get", new Face(ACTION_TEAM_TASK_MANAGE, ToolShape.STRUCTURED));
        builder.put("team_task_update", new Face(ACTION_TEAM_TASK_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_create", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_append", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_import", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_replace_range", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_clear", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_read", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("scratchpad_overview", new Face(ACTION_SCRATCHPAD_SELF_MANAGE, ToolShape.STRUCTURED));
        builder.put("acquire_credential", new Face(ACTION_CREDENTIAL_USE, ToolShape.STRUCTURED));
        var extras = new java.util.HashMap<String, List<String>>(EXTRA_ACTION_CLASSES);
        builder.putAll(extraFaces);
        extras.keySet().removeAll(extraFaces.keySet());
        this.extraActionClasses = Map.copyOf(extras);
        this.faces = Map.copyOf(builder);
    }
    public boolean known(String tool) {
        return tool != null && faces.containsKey(tool);
    }
    public Face faceOf(String tool) {
        Face face = tool == null ? null : faces.get(tool);
        return face != null ? face : new Face(PolicyLayer.UNCLASSIFIED_ACTION, ToolShape.OPAQUE);
    }
    public List<String> actionClassesOf(String tool) {
        Face face = faceOf(tool);
        List<String> extra = tool == null ? null : extraActionClasses.get(tool);
        if (extra == null || extra.isEmpty()) {
            return List.of(face.actionClass());
        }
        var classes = new java.util.LinkedHashSet<String>();
        classes.add(face.actionClass());
        classes.addAll(extra);
        return List.copyOf(classes);
    }
    public static boolean isMutationActionClass(String actionClass) {
        return ACTION_WRITE.equals(actionClass) || ACTION_DELETE.equals(actionClass);
    }
    public Optional<Face> configuredFace(String tool) {
        return Optional.ofNullable(tool == null ? null : faces.get(tool));
    }
    public Set<String> knownTools() {
        return faces.keySet();
    }
    public static Set<String> builtinActionClasses() {
        return Set.of(ACTION_READ, ACTION_WRITE, ACTION_DELETE, ACTION_EXEC, ACTION_NETWORK,
                ACTION_CREDENTIAL_USE, ACTION_CREDENTIAL_REVEAL, ACTION_CREDENTIAL_MANAGE,
                ACTION_CREATE_ACCOUNT, ACTION_CREATE_TEMPLATE, ACTION_MANAGE_WORKSPACE_AGENTS, ACTION_SPAWN_AGENT,
                ACTION_CREATE_SCHEDULED_TASK, ACTION_MANAGE_SCHEDULED_TASK, ACTION_MANAGE_ROLES,
                ACTION_CREATE_OWN_AGENT,
                ACTION_MEMORY_WRITE, ACTION_MEMORY_WRITE_SELF,
                ACTION_MANAGE_AGENT_PRINCIPALS, ACTION_MANAGE_WORKSPACE_MEMBERS,
                ACTION_READ_INSTANCE_CONTENT, ACTION_WRITE_INSTANCE_CONTENT,
                ACTION_VIEW_SECRET_CONTENT, ACTION_MANAGE_SKILL_LIBRARY,
                ACTION_MANAGE_PROVIDER_CONNECTIONS, ACTION_USE_WORKSPACE_RUNTIME,
                ACTION_MANAGE_WORKSPACE_RUNTIME, ACTION_MANAGE_WORKSPACE_POLICY,
                ACTION_GRANT_ANY_ATOM,
                ACTION_PLUGIN_MANAGE, ACTION_PLUGIN_BIND, ACTION_PLUGIN_INVOKE, ACTION_PLUGIN_DATA,
                ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG,
                ACTION_MANAGE_PERSONAL_SKILLS,
                ACTION_WRITE_WORKSPACE_CONTENT, ACTION_MANAGE_WORKSPACE_MCP,
                ACTION_MANAGE_ORG_UNITS, ACTION_MANAGE_ORG_UNIT_MEMBERS, ACTION_READ_ORG_UNIT_MEMBERS,
                ACTION_TEAM_TASK_MANAGE,
                ACTION_SESSION_PERMISSION_CONFIGURE,
                ACTION_MANAGE_SESSION_CONFIG,
                ACTION_AGENT_OWNER_READ, ACTION_AGENT_GOVERNANCE_READ,
                ACTION_AGENT_OWNER_CONFIGURE, ACTION_AGENT_CONFIGURE,
                ACTION_AGENT_OWNER_STOP, ACTION_AGENT_LIFECYCLE_MANAGE,
                ACTION_AGENT_OWNER_TRANSFER, ACTION_AGENT_OWNER_BREAK_GLASS,
                ACTION_ANNOUNCEMENT_PUBLISH, ACTION_DECISION_PROPOSE,
                ACTION_DECISION_EFFECTIVE, ACTION_WORKSPACE_TASK_MANAGE,
                ACTION_CALENDAR_WRITE,
                ACTION_AUTOMATION_SELF_MANAGE, ACTION_AUTOMATION_MANAGE,
                ACTION_SCRATCHPAD_SELF_MANAGE, ACTION_SCRATCHPAD_ADMIN_READ,
                ACTION_HARNESS_HISTORY_SEARCH, ACTION_HARNESS_HISTORY_READ,
                ACTION_APPROVE,
                ACTION_CLONE);
    }
    public static boolean isCredentialActionClass(String actionClass) {
        String bare = AtomNames.bare(actionClass);
        return bare != null && bare.startsWith(CREDENTIAL_ACTION_PREFIX);
    }
    public static boolean isApproveActionClass(String actionClass) {
        return ACTION_APPROVE.equals(AtomNames.bare(actionClass));
    }
    public static boolean isCanonicalCredentialResource(String resource) {
        if (resource == null || !resource.startsWith(CREDENTIAL_RESOURCE_PREFIX)) {
            return false;
        }
        if (CREDENTIAL_RESOURCE_WILDCARD.equals(resource)) {
            return true;
        }
        String candidate = resource.substring(CREDENTIAL_RESOURCE_PREFIX.length());
        try {
            UUID parsed = UUID.fromString(candidate);
            return parsed.toString().equals(candidate);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
    public static boolean isConcreteCredentialResource(String resource) {
        return isCanonicalCredentialResource(resource) && !CREDENTIAL_RESOURCE_WILDCARD.equals(resource);
    }
    public static boolean resourceCovers(String actionClass, String ceilingResource, String candidateResource) {
        if (ResourceNamespaces.mcpChannelRequiresExplicitGrant(ceilingResource, candidateResource)) {
            return false;
        }
        if (isCredentialActionClass(actionClass) && candidateResource != null
                && candidateResource.startsWith(CREDENTIAL_RESOURCE_PREFIX)) {
            return CREDENTIAL_RESOURCE_WILDCARD.equals(ceilingResource)
                    || ceilingResource.equals(candidateResource);
        }
        ResourceNamespaces.Matcher matcher = ResourceNamespaces.matcherOf(ceilingResource);
        if (matcher != null
                && ResourceNamespaces.namespaceOf(ceilingResource)
                .equals(ResourceNamespaces.namespaceOf(candidateResource))) {
            return ResourceNamespaces.matches(matcher, ceilingResource, candidateResource);
        }
        return LayeredPolicyResolver.matches(ceilingResource, candidateResource, ToolShape.STRUCTURED);
    }
}
