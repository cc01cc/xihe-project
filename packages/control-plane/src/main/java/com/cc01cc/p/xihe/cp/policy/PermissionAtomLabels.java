package com.cc01cc.p.xihe.cp.policy;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public final class PermissionAtomLabels {
    public static final String DEFAULT_LOCALE = "zh-CN";
    public static final String EN_LOCALE = "en-US";
    private static final Map<String, Map<String, String>> LABELS = build();
    private PermissionAtomLabels() {
    }
    public static String label(String atom, String locale) {
        Map<String, String> byLocale = LABELS.get(canonical(atom));
        if (byLocale == null) {
            return atom;
        }
        String resolved = normalize(locale);
        return byLocale.getOrDefault(resolved, byLocale.getOrDefault(DEFAULT_LOCALE, atom));
    }
    public static String normalize(String locale) {
        if (locale == null || locale.isBlank()) {
            return DEFAULT_LOCALE;
        }
        return locale.trim().toLowerCase(Locale.ROOT).startsWith("en") ? EN_LOCALE : DEFAULT_LOCALE;
    }
    private static Map<String, Map<String, String>> build() {
        Map<String, Map<String, String>> labels = new LinkedHashMap<>();
        put(labels, ToolFaceRegistry.ACTION_READ, "读取", "Read");
        put(labels, ToolFaceRegistry.ACTION_WRITE, "写入", "Write");
        put(labels, ToolFaceRegistry.ACTION_DELETE, "删除", "Delete");
        put(labels, ToolFaceRegistry.ACTION_EXEC, "执行命令", "Execute");
        put(labels, ToolFaceRegistry.ACTION_NETWORK, "出网访问", "Network access");
        put(labels, ToolFaceRegistry.ACTION_CREDENTIAL_USE, "使用凭证", "Use credential");
        put(labels, ToolFaceRegistry.ACTION_CREDENTIAL_REVEAL, "查看凭证明文", "Reveal credential");
        put(labels, ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE, "管理凭证", "Manage credentials");
        put(labels, ToolFaceRegistry.ACTION_CREATE_ACCOUNT, "创建实例账户", "Create instance account");
        put(labels, ToolFaceRegistry.ACTION_CREATE_TEMPLATE, "创建实例模板", "Create instance template");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
                "管理智能体（工作区）", "Manage agents (workspace)");
        put(labels, ToolFaceRegistry.ACTION_SPAWN_AGENT, "委派子智能体", "Delegate child agent");
        put(labels, ToolFaceRegistry.ACTION_CLONE, "分身", "Clone self");
        put(labels, ToolFaceRegistry.ACTION_CREATE_SCHEDULED_TASK,
                "创建定时任务", "Create scheduled task");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK,
                "管理定时任务", "Manage scheduled tasks");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_ROLES, "管理角色与绑定", "Manage roles & bindings");
        put(labels, ToolFaceRegistry.ACTION_CREATE_OWN_AGENT, "创建个人智能体", "Create personal agent");
        put(labels, ToolFaceRegistry.ACTION_MEMORY_WRITE, "写入智能体记忆", "Write agent memory");
        put(labels, ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF,
                "写入自己的智能体记忆", "Write own agent memory");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS,
                "管理智能体主体（实例）", "Manage agent principals (instance)");
        put(labels, ToolFaceRegistry.ACTION_AGENT_OWNER_READ,
                "查看 Agent 责任人可见记录", "Read Agent Owner-visible records");
        put(labels, ToolFaceRegistry.ACTION_AGENT_GOVERNANCE_READ,
                "查看 Agent 治理摘要", "Read Agent governance summary");
        put(labels, ToolFaceRegistry.ACTION_AGENT_OWNER_CONFIGURE,
                "配置 Agent 本体（责任人）", "Configure Agent (owner)");
        put(labels, ToolFaceRegistry.ACTION_AGENT_CONFIGURE,
                "配置 Agent（可委派）", "Configure Agent (delegable)");
        put(labels, ToolFaceRegistry.ACTION_AGENT_OWNER_STOP,
                "停用/启用 Agent（责任人）", "Stop or enable Agent (owner)");
        put(labels, ToolFaceRegistry.ACTION_AGENT_LIFECYCLE_MANAGE,
                "管理 Agent 生命周期", "Manage Agent lifecycle");
        put(labels, ToolFaceRegistry.ACTION_AGENT_OWNER_TRANSFER,
                "转移 Agent 责任人", "Transfer Agent Owner");
        put(labels, ToolFaceRegistry.ACTION_AGENT_OWNER_BREAK_GLASS,
                "破窗读取 Agent 私有正文", "Break-glass read of Agent private content");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS,
                "管理工作区成员", "Manage workspace members");
        put(labels, PermissionAtomCatalog.CAP_INSTANCE_SUPER, "实例超级管理员", "Instance super admin");
        put(labels, PermissionAtomCatalog.CAP_INSTANCE_ADMIN, "实例管理员", "Instance admin");
        put(labels, PermissionAtomCatalog.CAP_WORKSPACE_ADMIN, "工作区管理员", "Workspace admin");
        put(labels, ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT,
                "读取实例内容", "Read instance content");
        put(labels, ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT,
                "写实例内容", "Write instance content");
        put(labels, ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT,
                "查看密文内容", "View secret content");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_SKILL_LIBRARY,
                "管理技能库", "Manage skill library");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS,
                "管理个人技能库", "Manage personal skill library");
        put(labels, ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE,
                "管理共享任务板", "Manage team task board");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS,
                "管理模型连接", "Manage provider connections");
        put(labels, ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME,
                "使用工作区运行态", "Use workspace runtime");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME,
                "管理工作区运行态", "Manage workspace runtime");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY,
                "管理工作区策略", "Manage workspace policy");
        put(labels, ToolFaceRegistry.ACTION_SESSION_PERMISSION_CONFIGURE,
                "放宽会话权限档位", "Relax session permission tier");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_SESSION_CONFIG,
                "修改会话配置", "Manage session config");
        put(labels, ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH,
                "发布公告", "Publish announcements");
        put(labels, ToolFaceRegistry.ACTION_DECISION_PROPOSE,
                "提出决策", "Propose decisions");
        put(labels, ToolFaceRegistry.ACTION_DECISION_EFFECTIVE,
                "决策生效/作废", "Make or void decisions");
        put(labels, ToolFaceRegistry.ACTION_WORKSPACE_TASK_MANAGE,
                "管理工作区任务", "Manage workspace tasks");
        put(labels, ToolFaceRegistry.ACTION_CALENDAR_WRITE,
                "管理日历", "Manage calendar");
        put(labels, ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE,
                "管理自己的自动化订阅", "Manage own automation subscriptions");
        put(labels, ToolFaceRegistry.ACTION_AUTOMATION_MANAGE,
                "管理工作区自动化订阅", "Manage workspace automation subscriptions");
        put(labels, ToolFaceRegistry.ACTION_SCRATCHPAD_SELF_MANAGE,
                "管理自己的临时便签", "Manage own Scratchpad notes");
        put(labels, ToolFaceRegistry.ACTION_SCRATCHPAD_ADMIN_READ,
                "紧急读取私有便签", "Break-glass read of private Scratchpad notes");
        put(labels, ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH,
                "搜索导入历史", "Search imported harness history");
        put(labels, ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ,
                "读取导入历史正文", "Read imported harness history");
        put(labels, ToolFaceRegistry.ACTION_GRANT_ANY_ATOM,
                "授予任意原子（旁路）", "Grant any atom (bypass)");
        put(labels, ToolFaceRegistry.ACTION_PLUGIN_MANAGE,
                "管理插件（安装/启停）", "Manage plugins");
        put(labels, ToolFaceRegistry.ACTION_PLUGIN_BIND,
                "绑定插件到工作区", "Bind a plugin to a workspace");
        put(labels, ToolFaceRegistry.ACTION_PLUGIN_INVOKE,
                "调用已绑定插件", "Invoke a bound plugin");
        put(labels, ToolFaceRegistry.ACTION_PLUGIN_DATA,
                "读写插件数据面", "Read/write the plugin data plane");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG,
                "管理工作区默认配置", "Manage workspace-default config");
        put(labels, ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT,
                "写工作区配置", "Write workspace config");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP,
                "管理工作区 MCP 配置", "Manage workspace MCP servers");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS,
                "管理组织单元", "Manage org units");
        put(labels, ToolFaceRegistry.ACTION_MANAGE_ORG_UNIT_MEMBERS,
                "管理组织单元成员", "Manage org unit members");
        put(labels, ToolFaceRegistry.ACTION_READ_ORG_UNIT_MEMBERS,
                "查看组织单元成员", "View org unit members");
        put(labels, ToolFaceRegistry.ACTION_APPROVE,
                "审批请求", "Approve requests");
        return labels;
    }
    private static void put(Map<String, Map<String, String>> labels, String atom,
                            String zh, String en) {
        labels.put(canonical(atom), Map.of(DEFAULT_LOCALE, zh, EN_LOCALE, en));
    }
    private static String canonical(String atom) {
        if (atom == null || AtomNames.isPrefixed(atom)) {
            return atom;
        }
        return PermissionAtomCatalog.isCapabilityAtom(atom)
                ? AtomNames.capability(atom)
                : AtomNames.action(atom);
    }
}
