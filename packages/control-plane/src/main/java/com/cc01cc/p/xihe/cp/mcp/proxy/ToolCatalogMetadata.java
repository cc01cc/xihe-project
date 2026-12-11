package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * task-2227: the single CP-owned catalog metadata for every MCP tool.
 *
 * <p>The metadata rides on the ordinary MCP {@code _meta} field, under one namespace, so no
 * parallel tool list is introduced: {@code tools/list} remains the only catalog. The Agent reads
 * the same field to decide which schemas enter the first provider request and which stay behind
 * {@code tool_search}/{@code tool_call}.</p>
 *
 * <p>Eager is deliberately small: the core file/exec faces plus the two CP faces that unlock other
 * capabilities. Everything else is deferred. A namespace or a name in {@link #ALWAYS_LOAD_NAMES}
 * is an explicit exception (for example image/video tools whose names the model sees in a task
 * before any search could name them).</p>
 */
public final class ToolCatalogMetadata {

    public static final String META_NAMESPACE = "xihe/catalog";
    public static final String LOADING_EAGER = "eager";
    public static final String LOADING_DEFERRED = "deferred";
    public static final String RISK_LOW = "low";
    public static final String RISK_MEDIUM = "medium";
    public static final String RISK_HIGH = "high";
    public static final String RISK_CRITICAL = "critical";

    /** Schema bytes and token estimate for the declared provider face. */
    public record Reading(int total, int eager, int deferred, int alwaysLoad,
                          long allTokens, long declaredTokens) {
        public Map<String, Object> diagnostic() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("kind", "tool_catalog");
            out.put("total", total);
            out.put("eager", eager);
            out.put("deferred", deferred);
            out.put("alwaysLoad", alwaysLoad);
            out.put("allTokens", allTokens);
            out.put("declaredTokens", declaredTokens);
            return out;
        }
    }

    private static final Set<String> EAGER_NAMES = Set.of(
            "read_file", "read_file_range", "write_file", "edit_file", "apply_patch",
            "execute_command", "list_directory", "glob", "grep", "get_file_info",
            "skill_read", "spawn_agent", "acquire_credential");

    /** Name families whose whole namespace is explicit-load; a media task names these up front. */
    private static final Set<String> ALWAYS_LOAD_NAMESPACES = Set.of(
            "media", "image", "video", "mcp:media", "mcp:image", "mcp:video");

    private static final Set<String> ALWAYS_LOAD_NAMES = Set.of(
            "browser_take_screenshot", "extract_pdf_text");

    private static final Map<String, String> ZH_NAMES = Map.ofEntries(
            Map.entry("read_file", "读取文件"),
            Map.entry("read_file_range", "分段读取文件"),
            Map.entry("write_file", "写入文件"),
            Map.entry("edit_file", "编辑文件"),
            Map.entry("apply_patch", "应用补丁"),
            Map.entry("execute_command", "执行命令"),
            Map.entry("list_directory", "列出目录"),
            Map.entry("glob", "按模式查找文件"),
            Map.entry("grep", "搜索文本"),
            Map.entry("get_file_info", "查看文件信息"),
            Map.entry("skill_read", "读取技能正文"),
            Map.entry("spawn_agent", "派生 Agent"),
            Map.entry("acquire_credential", "获取凭据占位符"),
            Map.entry("git_status", "Git 状态"),
            Map.entry("git_diff", "Git 差异"),
            Map.entry("git_log", "Git 日志"),
            Map.entry("web_fetch", "抓取网页"),
            Map.entry("browser_navigate", "浏览器导航"),
            Map.entry("browser_snapshot", "浏览器快照"),
            Map.entry("browser_click", "浏览器点击"),
            Map.entry("browser_take_screenshot", "浏览器截图"),
            Map.entry("team_task_create", "创建团队任务"),
            Map.entry("team_task_list", "列出团队任务"),
            Map.entry("team_task_get", "读取团队任务"),
            Map.entry("team_task_update", "更新团队任务"),
            Map.entry("scratchpad_create", "创建草稿本"),
            Map.entry("scratchpad_append", "追加草稿"),
            Map.entry("scratchpad_import", "导入草稿"),
            Map.entry("scratchpad_replace_range", "替换草稿行"),
            Map.entry("scratchpad_clear", "清空草稿"),
            Map.entry("scratchpad_read", "读取草稿"),
            Map.entry("scratchpad_overview", "草稿概览"));

    private static final Map<String, String> ZH_DESCRIPTIONS = Map.ofEntries(
            Map.entry("read_file", "读取工作区文件内容。"),
            Map.entry("read_file_range", "读取工作区文件的一段内容。"),
            Map.entry("write_file", "把内容写入工作区文件。"),
            Map.entry("edit_file", "替换工作区文件中的文本。"),
            Map.entry("apply_patch", "按补丁修改工作区文件。"),
            Map.entry("execute_command", "在工作区沙盒中执行前台命令。"),
            Map.entry("list_directory", "列出工作区目录项。"),
            Map.entry("glob", "按通配模式列出工作区文件。"),
            Map.entry("grep", "在工作区文本中搜索。"),
            Map.entry("get_file_info", "读取工作区文件元信息。"),
            Map.entry("skill_read", "读取本次 Run 已绑定的技能正文。"),
            Map.entry("spawn_agent", "在当前工作区创建子 Agent 会话。"),
            Map.entry("acquire_credential", "为本次 Run 获取五分钟凭据占位符。"),
            Map.entry("git_status", "列出工作区 Git 仓库的未提交变更。"),
            Map.entry("git_diff", "读取工作区 Git 仓库的未提交差异。"),
            Map.entry("git_log", "读取工作区 Git 仓库的提交日志。"),
            Map.entry("web_fetch", "抓取公网 HTTPS 页面并返回文本或 Markdown。"),
            Map.entry("team_task_create", "在团队共享任务板上创建任务。"),
            Map.entry("team_task_list", "列出团队共享任务板。"),
            Map.entry("team_task_get", "按 taskId 读取团队任务。"),
            Map.entry("team_task_update", "更新或流转团队任务。"),
            Map.entry("scratchpad_create", "在私有草稿容器创建笔记本。"),
            Map.entry("scratchpad_append", "向笔记本追加 Markdown。"),
            Map.entry("scratchpad_import", "把工作区文件导入笔记本。"),
            Map.entry("scratchpad_replace_range", "替换笔记本的行区间。"),
            Map.entry("scratchpad_clear", "清空笔记本正文。"),
            Map.entry("scratchpad_read", "分段读取笔记本。"),
            Map.entry("scratchpad_overview", "列出草稿容器中的笔记本。"));

    private static final ToolFaceRegistry FACES = new ToolFaceRegistry();

    private ToolCatalogMetadata() {
    }

    public static String namespaceFor(String serverId) {
        if (McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId)) {
            return "cp";
        }
        if ("__system__".equals(serverId) || serverId == null || serverId.isBlank()) {
            return "core";
        }
        return "mcp:" + serverId;
    }

    /**
     * task-2283: one user-facing action label for an approval card. Known tools reuse the same
     * Chinese catalog name that {@link #catalog} publishes; an unknown tool gets a stable
     * "执行工具 {name}" fallback instead of the internal wire name standing alone. No second
     * name table is introduced here.
     */
    public static String actionLabel(String name) {
        if (name == null || name.isBlank()) {
            return "执行工具";
        }
        return ZH_NAMES.getOrDefault(name, "执行工具 " + name);
    }

    public static boolean alwaysLoad(String name, String namespace) {
        return ALWAYS_LOAD_NAMES.contains(name) || ALWAYS_LOAD_NAMESPACES.contains(namespace);
    }

    public static String loading(String name, String namespace) {
        return alwaysLoad(name, namespace) || EAGER_NAMES.contains(name)
                ? LOADING_EAGER : LOADING_DEFERRED;
    }

    public static String risk(String name) {
        try {
            String action = FACES.faceOf(name).actionClass();
            if (ToolFaceRegistry.ACTION_READ.equals(action)) {
                return RISK_LOW;
            }
            if (ToolFaceRegistry.ACTION_WRITE.equals(action)) {
                return RISK_MEDIUM;
            }
            if (ToolFaceRegistry.ACTION_DELETE.equals(action)) {
                return RISK_CRITICAL;
            }
            if (ToolFaceRegistry.ACTION_EXEC.equals(action)
                    || ToolFaceRegistry.ACTION_NETWORK.equals(action)) {
                return RISK_HIGH;
            }
            // E.g. an explicitly classified custom face: higher bucket is still the safe one.
            return RISK_HIGH;
        } catch (RuntimeException unknownFace) {
            // Unknown is not low: it is an unclassified face, and the higher bucket is the safe one.
            return RISK_HIGH;
        }
    }

    /** A copy of the tool with the CP metadata attached under the protocol `_meta` field. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> enrich(Map<String, Object> tool, String serverId) {
        Object rawName = tool.get("name");
        if (!(rawName instanceof String) || ((String) rawName).isBlank()) {
            return tool;
        }
        String name = (String) rawName;
        Map<String, Object> copy = new LinkedHashMap<>(tool);
        Map<String, Object> meta = new LinkedHashMap<>();
        Object existing = copy.get("_meta");
        if (existing instanceof Map<?, ?>) {
            @SuppressWarnings("unchecked")
            Map<Object, Object> map = (Map<Object, Object>) existing;
            map.forEach((key, value) -> meta.put(String.valueOf(key), value));
        }
        String englishDescription = String.valueOf(tool.getOrDefault("description", ""));
        meta.put(META_NAMESPACE, catalog(name, serverId, englishDescription));
        copy.put("_meta", meta);
        return copy;
    }

    /**
     * The same catalog metadata that {@link #enrich} publishes under {@code _meta}, without the
     * MCP envelope. The descriptor resource view consumes this helper so built-in tools and MCP
     * tools cannot drift into two separate namespace/load/risk tables.
     */
    public static Map<String, Object> catalog(String name, String serverId, String description) {
        String namespace = namespaceFor(serverId);
        boolean alwaysLoadFlag = alwaysLoad(name, namespace);
        String loading = alwaysLoadFlag || EAGER_NAMES.contains(name)
                ? LOADING_EAGER : LOADING_DEFERRED;
        String englishDescription = description == null ? "" : description;

        Map<String, Object> displayName = new LinkedHashMap<>();
        displayName.put("en", name);
        displayName.put("zh", ZH_NAMES.getOrDefault(name, name));

        Map<String, Object> descriptions = new LinkedHashMap<>();
        descriptions.put("en", englishDescription);
        descriptions.put("zh", ZH_DESCRIPTIONS.getOrDefault(name, englishDescription));

        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("namespace", namespace);
        catalog.put("loading", loading);
        catalog.put("alwaysLoad", alwaysLoadFlag);
        catalog.put("risk", risk(name));
        catalog.put("displayName", displayName);
        catalog.put("description", descriptions);
        return catalog;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> metadataOf(Map<String, Object> tool) {
        Object meta = tool.get("_meta");
        if (!(meta instanceof Map<?, ?> outer)) {
            return Map.of();
        }
        Object catalog = outer.get(META_NAMESPACE);
        return catalog instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    public static boolean isDeferred(Map<String, Object> tool) {
        return LOADING_DEFERRED.equals(String.valueOf(metadataOf(tool).get("loading")));
    }

    /** Enrich every tool with the server id its issued name maps to. */
    public static List<Map<String, Object>> enrichAll(
            List<Map<String, Object>> tools, Map<String, String> mapping) {
        List<Map<String, Object>> enriched = new ArrayList<>(tools.size());
        for (Map<String, Object> tool : tools) {
            Object raw = tool.get("name");
            String name = raw instanceof String value ? value : null;
            enriched.add(enrich(tool, name == null ? null : mapping.get(name)));
        }
        return enriched;
    }

    /** Reading over the full catalog and over only the schemas the first provider request declares. */
    public static Reading measure(List<Map<String, Object>> tools, ObjectMapper json) {
        int eager = 0;
        int deferred = 0;
        int alwaysLoad = 0;
        long allTokens = 0L;
        long declaredTokens = 0L;
        for (Map<String, Object> tool : tools) {
            long tokens = tokens(tool, json);
            allTokens += tokens;
            Map<String, Object> meta = metadataOf(tool);
            if (Boolean.TRUE.equals(meta.get("alwaysLoad"))) {
                alwaysLoad++;
            }
            if (isDeferred(tool)) {
                deferred++;
            } else {
                eager++;
                declaredTokens += tokens;
            }
        }
        return new Reading(tools.size(), eager, deferred, alwaysLoad, allTokens, declaredTokens);
    }

    /** The tools whose full schema a first provider request may declare. */
    public static List<Map<String, Object>> declaredOnly(List<Map<String, Object>> tools) {
        List<Map<String, Object>> declared = new ArrayList<>(tools.size());
        for (Map<String, Object> tool : tools) {
            if (!isDeferred(tool)) {
                declared.add(tool);
            }
        }
        return declared;
    }

    private static long tokens(Map<String, Object> tool, ObjectMapper json) {
        try {
            return Math.max(1L, json.writeValueAsString(tool).length() / 4L);
        } catch (RuntimeException unreadable) {
            return 1L;
        }
    }
}
