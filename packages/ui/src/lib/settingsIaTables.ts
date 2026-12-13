/**
 * 设置 / 资源 IA 的**纯数据表**：层常量表、域标签表、资源×层矩阵、资源左栏分组与资源类型表。
 *
 * <p>从 `lib/settingsIa.ts` 下沉：这里**没有逻辑**，只有字面量与类型；原文件用
 * `export { … } from` 原样再导出，消费方的 import 路径与名字零变化
 * （`settingsIa` 仍是域宇宙 / 矩阵的唯一 SSOT，判据在那边）。</p>
 */

import type { ConfigDomain } from "../stores/config";
import type { BackendGap, SettingsLayer, SettingsNavItem } from "./settingsIa";
import type { I18nKey } from "../i18n/generated/I18nKey";

/** 全局设置三层；workspace-default 是部署级默认值行集，不是 per-workspace 层。 */
export const SETTINGS_LAYERS_LOW_TO_HIGH: readonly SettingsLayer[] = [
    "instance",
    "user",
    "workspace-default",
];

/** 显示顺序 = 层进顺序；禁止再手写第二份字面量。 */
export const SETTINGS_LAYERS: readonly SettingsLayer[] = [...SETTINGS_LAYERS_LOW_TO_HIGH];

/** 域的本地化 key（左栏、面包屑、域页 h2 共用）。 */
export const DOMAIN_LABEL_KEY: Record<ConfigDomain, I18nKey> = {
    "model-config": "settings.groupModelConfig",
    embedding: "settings.domainEmbedding",
    rag: "settings.domainRag",
    "agent-config": "settings.groupAgentConfig",
    "agent-profile": "settings.domainAgentProfile",
    "user-preference": "settings.domainUserPreference",
    logging: "settings.domainLogging",
    "approval-policy": "settings.domainApprovalPolicy",
    "job-policy": "settings.domainJobPolicy",
    "provider-egress": "settings.domainProviderEgress",
};

/**
 * Read-only UI component catalog (`/components`).
 *
 * <p>It is an instance-level utility page, not a configuration domain. The settings
 * navigation appends it after the instance domains so the global rail stays a stable
 * module list; the route still uses the named route constant below.</p>
 */
export const CATALOG_COMPONENTS_PATH = "/components";

/** Name of the catalog route in the product router; settings navigation and the gate read it. */
export const CATALOG_COMPONENTS_ROUTE = "components";

export const CATALOG_SETTINGS_NAV_ITEM: SettingsNavItem = {
    id: "components",
    labelKey: "catalog.navLabel",
    path: CATALOG_COMPONENTS_PATH,
};

/** 全局设置模块的稳定入口；真正的默认层由 `defaultSettingsPath()` 按权限投影选择。 */
export const SETTINGS_ENTRY_PATH = "/settings";

/** 资源模块的稳定入口；真正的默认资源由 `defaultResourcePath()` 选择。 */
export const RESOURCES_ENTRY_PATH = "/resources";

/** 写 workspace-default 层的唯一能力原子（CP 用自己的 catalog 求值，UI 不复制名单）。 */
export const WORKSPACE_DEFAULT_CONFIG_ATOM = "MANAGE_WORKSPACE_DEFAULT_CONFIG";

export type ResourceLayer = "INSTANCE" | "WORKSPACE" | "USER";

/** 显示顺序 = 层进顺序的**反序**（高 → 低）：我的 → 本工作区 → 全平台。 */
export const RESOURCE_LAYERS: readonly ResourceLayer[] = ["USER", "WORKSPACE", "INSTANCE"];

export type ResourceId =
    | "credentials"
    | "mcp"
    | "skills"
    | "scratchpad"
    | "knowledge"
    | "tool-descriptors"
    | "tool-faces"
    | "model-templates"
    | "agent-templates";

/**
 * 资源左栏的分组（tool-and-mcp-design §1）。
 *
 * <p>用户裁定：**MCP 不是一级资源，它属于「工具」**。第一阶段「工具」组里只有 MCP
 * （设计 §6：内置 / 浏览器两个工具面还没有对应的资源实体与页面，不预埋空壳）。
 * 分组顺序 = 显示顺序；未声明 `navGroup` 的资源留在「资源」组。</p>
 */
export const RESOURCE_NAV_GROUPS = [
    { id: "personal", labelKey: "resources.navGroupPersonal" },
    { id: "tools", labelKey: "resources.navGroupTools" },
    { id: "resources", labelKey: "resources.navGroup" },
] as const;
export type ResourceNavGroupId = (typeof RESOURCE_NAV_GROUPS)[number]["id"];

/**
 * 某一层的进入门槛。**只允许两种来源**，都必须是 CP 自己守卫的原文，不许写角色名特判
 * （工作区硬规则 + design.md 决策 2 的风险判据）：
 * - `capability: "instance:admin"`：CP 控制器上就是
 *   `@PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")`
 *   （`InstanceCredentialController.java:61`），这是**CP 的选择**，不是 UI 抄角色；
 * - `atom`：实例域 action atom（`MANAGE_SKILL_LIBRARY` 等）。
 *
 * 缺省（无 `requires`）= 任何已认证调用者都能读该层（CP 这些读面就是 `isAuthenticated()`）。
 */
export type ResourceLayerRequires = { capability: "instance:admin" } | { atom: string };

export interface ResourceLayerRule {
    layer: ResourceLayer;
    requires?: ResourceLayerRequires;
    /** 数据按工作区归属：页面从当前页签上下文取 workspaceId，取不到时给「先选工作区」态。 */
    needsWorkspace?: boolean;
}

export interface ResourceDef {
    id: ResourceId;
    labelKey: I18nKey;
    /** 左栏分组；缺省 = `resources`（资源本体）；mcp → `tools`。 */
    navGroup?: ResourceNavGroupId;
    /** 该资源**真实存在**的层（= `spec/resource-layer-matrix.md` 的结论；顺序随 `RESOURCE_LAYERS`）。 */
    layerRules: readonly ResourceLayerRule[];
    /** 打开 `/resources/<id>` 时落在哪一层（该资源最具体、且后端已实现的那层）。 */
    defaultLayer: ResourceLayer;
    /** 后端缺口（无实体）⇒ 不注册真页面，左栏按缺口渲染（D7：留位不隐藏）。 */
    gaps?: BackendGap[];
    gapNoteKey?: I18nKey;
}

/**
 * 资源×层矩阵（唯一一份）。逐条依据 = 资源层审计的 §5 结论；
 * **不是** `LAYER_DOMAINS`（资源面不进配置矩阵）。
 */
export const RESOURCE_DEFS: readonly ResourceDef[] = [
    {
        id: "scratchpad",
        labelKey: "workspaceNav.scratchpad",
        navGroup: "personal",
        layerRules: [{ layer: "USER" }],
        defaultLayer: "USER",
    },
    {
        id: "credentials",
        labelKey: "settings.ia.resourceCredentials",
        // 三层都是真实体：`owner_type = USER / WORKSPACE / INSTANCE`（CHECK 约束）。
        layerRules: [
            { layer: "USER" },
            { layer: "WORKSPACE", needsWorkspace: true },
            { layer: "INSTANCE", requires: { capability: "instance:admin" } },
        ],
        defaultLayer: "USER",
    },
    {
        id: "mcp",
        labelKey: "settings.ia.resourceMcp",
        // MCP 归到「工具」组，不是资源一级项。
        navGroup: "tools",
        // 没有个人层：`mcp_remote_servers.workspace_id NOT NULL`（audit §F G1）。
        /**
         * 真栈口径：五个实例 MCP 端点（含 GET）统一要求
         * `@requesterAuthority.holdsCapabilityAtom('instance:admin')` —— 注册表携带出口地址
         * 与凭据引用，读面不放开。因此 INSTANCE 层的门槛就是能力位本身；
         * `InstanceMcpPanel` 在非管理员时不取数、只给一条非阻断说明（不渲染 403 原文）。
         */
        layerRules: [
            { layer: "WORKSPACE", needsWorkspace: true },
            { layer: "INSTANCE", requires: { capability: "instance:admin" } },
        ],
        defaultLayer: "WORKSPACE",
    },
    {
        id: "skills",
        labelKey: "settings.ia.resourceSkills",
        /**
         * 三层：全平台（`GET /skills` 默认 instance）+ 本工作区（`?definitionScope=workspace`，
         * `api.ts:3657`）+ **个人**（`T2b.3`：`?definitionScope=user`，契约 `openapi.yaml:5465`
         * 「takes no id (the caller is the owner)」，CP `SkillLibraryService.list:52-61` 已实现）。
         *
         * <p><b>`USER` 层不给 `requires`</b>：读面**不挂任何原子**
         * —— `MANAGE_PERSONAL_SKILLS` 只管写面，撤销它之后**读仍开放**，只有写面 403。
         * ⇒ 把 tab 置灰会让没有该原子的用户**连自己已存的个人技能都看不到**（比"看不到按钮"
         * 严重得多）。该原子只门统一技能列表里的写入口。</p>
         *
         * <p>实例层读面任何已认证调用者都能进（openapi「visible to every authenticated caller」）；
         * 写面原子 `MANAGE_SKILL_LIBRARY` 由统一列表的写入口自己守（不在层上重复挡）。</p>
         */
        layerRules: [
            { layer: "USER" },
            { layer: "WORKSPACE", needsWorkspace: true },
            { layer: "INSTANCE" },
        ],
        defaultLayer: "WORKSPACE",
    },
    {
        id: "knowledge",
        labelKey: "settings.ia.resourceKnowledge",
        // G3：CP 无库实体（无表、无 CRUD），只有 4 个按 workspace 分区的代理端点 ⇒ 缺口，留位不隐藏。
        layerRules: [],
        defaultLayer: "WORKSPACE",
        gaps: ["G3"],
        gapNoteKey: "settings.ia.gapNoteKnowledge",
    },
];
