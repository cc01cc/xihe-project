import {
    INSTANCE_DOMAINS,
    LAYER_DOMAINS,
    type ConfigDomain,
    type ConfigLayer,
} from "../stores/config";

/**
 * PLAN-0752 M1：层 × 域矩阵、路由解析、左栏分组的纯逻辑层。
 *
 * <p>路由注册、左栏、404 判定必须共用同一份矩阵；矩阵本身来自 `stores/config` 的
 * `LAYER_DOMAINS`（CP 白名单镜像），本模块只做查询与分组。工作区层现值以
 * `WORKSPACE_WRITABLE_DOMAINS` / `WORKSPACE_DEFAULT_WRITABLE_DOMAINS` 为准。</p>
 */

/** 设置区可出现的层 = ConfigLayer 减去 per-workspace 层；加层与收窄必须同批提交。 */
export type SettingsLayer = Exclude<ConfigLayer, "workspace">;

/** 全局设置三层；workspace-default 是部署级默认值行集，不是 per-workspace 层。 */
export const SETTINGS_LAYERS_LOW_TO_HIGH: readonly SettingsLayer[] = [
    "instance",
    "user",
    "workspace-default",
];

/** 显示顺序 = 层进顺序；禁止再手写第二份字面量。 */
export const SETTINGS_LAYERS: readonly SettingsLayer[] = [...SETTINGS_LAYERS_LOW_TO_HIGH];

/** 用户层不可写的域（= 用户层矩阵里没有的那些）：logging / approval-policy / job-policy。 */
export function isInstanceOnlyForUser(domain: ConfigDomain): boolean {
    return !LAYER_DOMAINS.user.includes(domain);
}

/** 域的本地化 key（左栏、面包屑、域页 h2 共用）。 */
export const DOMAIN_LABEL_KEY: Record<ConfigDomain, string> = {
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

export type ResolveLayerRouteResult =
    | { ok: true; layer: SettingsLayer; domain: ConfigDomain }
    | { ok: false; reason: "unknown-layer" | "unknown-domain" | "domain-not-in-layer" };

export function isSettingsLayer(value: unknown): value is SettingsLayer {
    return typeof value === "string" && (SETTINGS_LAYERS as readonly string[]).includes(value);
}

export function isConfigDomain(value: unknown): value is ConfigDomain {
    return typeof value === "string" && (INSTANCE_DOMAINS as readonly string[]).includes(value);
}

/**
 * 某域在哪些层可写（**顺序 = `SETTINGS_LAYERS` 顺序（低 → 高）**，与左栏自上而下同源）。
 * 要「高 → 低」渲染（右栏徽标那种）的消费方必须自己取反序 —— 本函数不做这件事。
 */
export function layersForDomain(domain: ConfigDomain): SettingsLayer[] {
    return SETTINGS_LAYERS.filter((layer) => LAYER_DOMAINS[layer].includes(domain));
}

export function domainsForLayer(layer: SettingsLayer): readonly ConfigDomain[] {
    return LAYER_DOMAINS[layer];
}

/** 该域在该层是否存在于矩阵里（不存在 ⇒ 路由不注册 ⇒ 404，V3/V25）。 */
export function domainRouteExists(layer: unknown, domain: unknown): boolean {
    return resolveLayerRoute(layer, domain).ok;
}

/**
 * 路由参数 → 域。三处（路由注册 / 左栏 / 404 兜底）共用，纯函数便于单测。
 *
 * <p>返回 `reason` 而不是布尔，是为了让 404 视图能区分"层不认识"与"域不认识"，
 * 也给后续 M2 的 T2.3（logging 在 user 层）留可读的错误分类。</p>
 */
export function resolveLayerRoute(layer: unknown, domain: unknown): ResolveLayerRouteResult {
    if (!isSettingsLayer(layer)) return { ok: false, reason: "unknown-layer" };
    if (!isConfigDomain(domain)) return { ok: false, reason: "unknown-domain" };
    if (!domainRouteExistsInMatrix(layer, domain)) {
        return { ok: false, reason: "domain-not-in-layer" };
    }
    return { ok: true, layer, domain };
}

function domainRouteExistsInMatrix(layer: SettingsLayer, domain: ConfigDomain): boolean {
    return LAYER_DOMAINS[layer].includes(domain);
}

/**
 * 从 URL 路径反推层（V3/V25 的 404 兜底用）。
 *
 * <p>为什么需要它：`/settings/:pathMatch(.*)*` 这类兜底路由没有「层×域」参数，若给它写死
 * `meta.settingsLayer = "instance"`，`/settings/user/logging` 的 404 页会顶着「实例配置」的层标题
 * ——文案/左栏都对，只有层身份在说胡话（2026-11-10 量测实测，task-66 V03d/V03e）。
 * 层是外框，只有**一个**地方决定它：路由 meta 有则用，没有则从这里按路径推导。</p>
 */
export function settingsLayerForPath(path: string): SettingsLayer {
    if (path.startsWith("/settings/workspace-default")) return "workspace-default";
    return path.startsWith("/settings/user") ? "user" : "instance";
}

/**
 * 左栏条目：**一域一条**。
 *
 * <p>task-1411（2026-11-28 用户裁定 C）：组页机制（`SETTINGS_GROUPS` / 组折叠）随并域一起删除 ——
 * 原来折叠成组的三域已并成 `model-config`、两域已并成 `agent-config`，条数不再靠折叠维持。
 * 旧组 id 与单域 URL 一样不留别名（D-1953）：`/settings/<layer>/model-config` 现在是域页本身。</p>
 */
export interface SettingsNavItem {
    id: string;
    labelKey: string;
    path: string;
    /**
     * task-63：**目的页的页标题键**（左栏条目名之外的正名）。
     *
     * <p>为什么左栏条目与页标题要分开两个键：左栏是「入口名」（短，如「监控」），页头是
     * 「这一页是什么」（如「系统状态」）。硬要求两者同名会把页头压成两个字的菜单词；
     * 但面包屑末段必须显示页名而不是入口名，所以这里显式登记，由
     * `settingsPageTitleKey()` 供面包屑查——单一来源，不在布局里另造映射表。</p>
     */
    pageTitleKey?: string;
}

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

const CATALOG_SETTINGS_NAV_ITEM: SettingsNavItem = {
    id: "components",
    labelKey: "catalog.navLabel",
    path: CATALOG_COMPONENTS_PATH,
};

export function navItemsForLayer(layer: SettingsLayer): SettingsNavItem[] {
    const domainItems = domainsForLayer(layer)
        // provider-egress is an instance config domain but lives in the security IA group.
        .filter((domain) => !(layer === "instance" && domain === "provider-egress"))
        .map((domain) => ({
            id: domain,
            labelKey: DOMAIN_LABEL_KEY[domain],
            path: settingsDomainPath(layer, domain),
        }));
    return layer === "instance" ? [...domainItems, CATALOG_SETTINGS_NAV_ITEM] : domainItems;
}

/** 全局设置模块的稳定入口；真正的默认层由 `defaultSettingsPath()` 按权限投影选择。 */
export const SETTINGS_ENTRY_PATH = "/settings";

/** 资源模块的稳定入口；真正的默认资源由 `defaultResourcePath()` 选择。 */
export const RESOURCES_ENTRY_PATH = "/resources";

/** 全局设置页的域路径（instance / workspace-default / user 三层都进 `/settings`）。 */
export function settingsDomainPath(layer: SettingsLayer, domain: ConfigDomain): string {
    return `${SETTINGS_ENTRY_PATH}/${layer}/${domain}`;
}

/** 层默认页：落到该层矩阵里的第一个域。 */
export function defaultLayerPath(layer: SettingsLayer): string {
    const first = LAYER_DOMAINS[layer][0];
    return first ? settingsDomainPath(layer, first) : "/settings/user/model-config";
}

/**
 * 全局设置入口的权限投影。
 *
 * <p>实例配置域的读门是动作原子 `READ_INSTANCE_CONTENT`（`SettingsDomainView` 与 CP
 * `ConfigController.canReadInstanceContent()` 同轴），不是角色名或能力位。入口必须在投影
 * 落定后按这个事实选择落点，避免先落实例层再吃 403。</p>
 */
export interface SettingsEntryAccess {
    canReadInstanceContent: boolean;
}

/** 当前主体可获得的全部设置入口落点；路由门用它做默认落点契约普查。 */
export const SETTINGS_ENTRY_TARGETS: readonly string[] = [
    defaultLayerPath("instance"),
    defaultLayerPath("user"),
];

/** 全局设置入口的默认落点：实例内容可读才进实例层，否则直接进个人层。 */
export function defaultSettingsPath(access: SettingsEntryAccess): string {
    return access.canReadInstanceContent ? defaultLayerPath("instance") : defaultLayerPath("user");
}

/** PLAN-0766 T3.3：写 workspace-default 层的唯一能力原子（CP 用自己的 catalog 求值，UI 不复制名单）。 */
export const WORKSPACE_DEFAULT_CONFIG_ATOM = "MANAGE_WORKSPACE_DEFAULT_CONFIG";

export function isWorkspaceDefaultLayer(layer: SettingsLayer): boolean {
    return layer === "workspace-default";
}

/**
 * PLAN-0772 M2：资源面（`/resources/*`）自己的层轴。
 *
 * <p><b>为什么不直接沿用 `SETTINGS_LAYERS`</b>（task-188 实测）：配置层的枚举是
 * instance / user / workspace-default，其中 `workspace-default` 是「部署级默认值行集」，不是资源归属；
 * 而资源面要的 `workspace` 恰好是 task-253 从全局设置里退役的那一层。两侧不是同一个集合，
 * 硬映射会把 `workspace-default` 当成资源层、把 `workspace` 漏掉。</p>
 *
 * <p>因此**资源层清单只在本模块出现这一份**（组件里不许再写第二份，理由同 `LAYER_DOMAINS`）。
 * wire 值用大写（`?layer=USER|WORKSPACE|INSTANCE`，design.md 决策 9 / verify V11）；解析时大小写都收
 * —— 手输小写不该 404，但**输出一律大写**，避免同一个 URL 有两种写法。</p>
 */
export type ResourceLayer = "INSTANCE" | "WORKSPACE" | "USER";

/** 显示顺序 = 层进顺序的**反序**（高 → 低）：我的 → 本工作区 → 全平台。 */
export const RESOURCE_LAYERS: readonly ResourceLayer[] = ["USER", "WORKSPACE", "INSTANCE"];

/**
 * 资源面的四个资源（一资源一页 + 层 tab，不是每层一页：design.md 决策 2）。
 *
 * <p><b>`agents` 曾在这里是第五个（task-96 摘除）</b>：用户裁定「**智能体是组织成员，不是资源**」
 * ⇒ 资源区不再有智能体页。三个层的落点各自独立（个人与实例层 → 组织成员页 `/members`、
 * 工作区不变），旧 URL 在 `router/index.ts` 里 302 到这些落点（**不在** `lib/legacyRoutes.ts`
 * —— 那个文件是「一次性删除、不留 redirect」语义）。
 * task-1471 起实例层管理也并入成员详情，设置区不再有独立页。</p>
 */
export type ResourceId =
    | "credentials"
    | "mcp"
    | "skills"
    | "scratchpad"
    | "knowledge"
    | "tool-descriptors"
    | "tool-faces"
    | "model-templates"
    | "context-templates";

/**
 * 资源左栏的分组（task-1494 / tool-and-mcp-design §1）。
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
 * - `atom`：实例域 action atom（`MANAGE_SKILL_LIBRARY` 等，见 `SkillsPanel.vue:42`）。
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
    labelKey: string;
    /** 左栏分组；缺省 = `resources`（资源本体）。task-1494：mcp → `tools`。 */
    navGroup?: ResourceNavGroupId;
    /** 该资源**真实存在**的层（= `spec/resource-layer-matrix.md` 的结论；顺序随 `RESOURCE_LAYERS`）。 */
    layerRules: readonly ResourceLayerRule[];
    /** 打开 `/resources/<id>` 时落在哪一层（该资源最具体、且后端已实现的那层）。 */
    defaultLayer: ResourceLayer;
    /** 后端缺口（无实体）⇒ 不注册真页面，左栏按缺口渲染（D7：留位不隐藏）。 */
    gaps?: BackendGap[];
    gapNoteKey?: string;
}

/**
 * 资源×层矩阵（PLAN-0772 M2 的唯一一份）。逐条依据见
 * `internal/A03-xihe/evidence/2026-11-12-ia-resource-extraction/README.md` §5 与
 * `spec/resource-layer-matrix.md`；**不是** `LAYER_DOMAINS`（资源面不进配置矩阵，D-1006 B6）。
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
        // 三层都是真实体：`owner_type = USER / WORKSPACE / INSTANCE`（D-1007，V63 CHECK）。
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
        // task-1494：MCP 归到「工具」组，不再是资源一级项。
        navGroup: "tools",
        // 没有个人层：`mcp_remote_servers.workspace_id NOT NULL`（audit §F G1）。
        /**
         * task-1493 真栈口径：五个实例 MCP 端点（含 GET）统一要求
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
         * <p><b>`USER` 层不给 `requires`</b>（`T2b.2` 交付后改的真话）：读面**不挂任何原子**
         * —— P-189-3 明写撤销 `MANAGE_PERSONAL_SKILLS` 之后**读仍开放**，只有写面 403。
         * ⇒ 把 tab 置灰会让没有该原子的用户**连自己已存的个人技能都看不到**（比"看不到按钮"
         * 严重得多）。该原子只门面板里的「导入技能」按钮，见 `PersonalSkillsPanel`。</p>
         *
         * <p>实例层读面任何已认证调用者都能进（openapi「visible to every authenticated caller」）；
         * 写面原子 `MANAGE_SKILL_LIBRARY` 由面板自己守（不在 tab 上重复挡）。</p>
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

/**
 * task-1686：内置工具不是资源实体，但它是资源区「工具」组里的一个**可编辑面**。
 *
 * <p>单独定义、不塞进 `RESOURCE_DEFS`：后者回答「有资源实体的资源」，被
 * `resourceGroups()`、资源详情路由与工作区资源页共同消费；把工具分类塞进去会让
 * 「四个资源 × 层」的实体矩阵凭空多出一格，也会给一个没有 `:pk` 详情面的 id 注册详情路由。
 * 本定义只供资源模块的**导航与页面宿主**使用（`resourceNavGroups()` / `resourceDef()`）。</p>
 *
 * <p>descriptor 详情有三层配置：实例定义默认值与硬边界，工作区只能收紧，会话只写
 * 实际值。资源页本身承载 INSTANCE / WORKSPACE 两层入口；会话入口由会话配置面板
 * 复用同一组件。`tool-faces` 只是分类/审批形状的次级页，不承载运行参数。</p>
 */
const BUILTIN_TOOLS_RESOURCE_DEF = {
    id: "tool-descriptors",
    labelKey: "settings.builtInTools",
    navGroup: "tools",
    layerRules: [{ layer: "INSTANCE" }, { layer: "WORKSPACE", needsWorkspace: true }],
    defaultLayer: "INSTANCE",
} satisfies ResourceDef;

/**
 * task-1857: tool classification stays reachable as a secondary page. It is not a second
 * descriptor surface and does not own runtime parameter values.
 */
const TOOL_FACES_RESOURCE_DEF = {
    id: "tool-faces",
    labelKey: "settings.builtInToolsClassification",
    navGroup: "tools",
    layerRules: [{ layer: "INSTANCE" }],
    defaultLayer: "INSTANCE",
} satisfies ResourceDef;

/**
 * task-2085: model request templates are config-backed, not a new entity table.
 * The page is a resource-area host for discovery and projection only.
 */
const MODEL_TEMPLATES_RESOURCE_DEF = {
    id: "model-templates",
    labelKey: "resources.modelTemplates.navLabel",
    navGroup: "resources",
    layerRules: [{ layer: "USER" }],
    defaultLayer: "USER",
} satisfies ResourceDef;

/**
 * task-2086: context templates are a separate config-backed resource page.
 * They keep ContextTemplateService as the only cross-layer resolver.
 */
const CONTEXT_TEMPLATES_RESOURCE_DEF = {
    id: "context-templates",
    labelKey: "resources.contextTemplates.navLabel",
    navGroup: "resources",
    layerRules: [{ layer: "USER" }],
    defaultLayer: "USER",
} satisfies ResourceDef;

/** 资源面导航与页面宿主可解析的全部 id（实体资源 + 资源区工具面）。 */
const RESOURCE_PAGE_DEFS: readonly ResourceDef[] = [
    ...RESOURCE_DEFS,
    BUILTIN_TOOLS_RESOURCE_DEF,
    TOOL_FACES_RESOURCE_DEF,
    MODEL_TEMPLATES_RESOURCE_DEF,
    CONTEXT_TEMPLATES_RESOURCE_DEF,
];

export function isResourceId(value: unknown): value is ResourceId {
    return (
        typeof value === "string" &&
        (RESOURCE_PAGE_DEFS as readonly ResourceDef[]).some((d) => d.id === value)
    );
}

export function isResourceLayer(value: unknown): value is ResourceLayer {
    return typeof value === "string" && (RESOURCE_LAYERS as readonly string[]).includes(value);
}

export function resourceDef(id: ResourceId): ResourceDef {
    const def = RESOURCE_PAGE_DEFS.find((candidate) => candidate.id === id);
    if (!def) throw new Error(`unknown resource id: ${id}`);
    return def;
}

/** 该资源真实存在的层（顺序 = `RESOURCE_LAYERS` 的高 → 低）。 */
export function layersForResource(id: ResourceId): readonly ResourceLayer[] {
    return resourceDef(id).layerRules.map((rule) => rule.layer);
}

/**
 * 该资源**在资源区还能当页签用**的层 —— `layersForResource` 去掉已迁到工作区设置的 WORKSPACE 层
 * （task-145 / DSD-1511：MVP 前不留「请到别处」空壳页签）。
 *
 * <p>为什么需要第二个函数而不是改 `layersForResource`：后者回答的是**后端有什么实体**
 * （`owner_type` 三层都是真表、layerRules 是真话），用它当「有哪些页签」的来源就会把
 * 已迁层继续渲染成一张指路卡。两个问题分开回答，页签来源才只能是 UI 事实。</p>
 */
export function visibleLayersForResource(id: ResourceId): readonly ResourceLayer[] {
    return layersForResource(id).filter(
        (layer) => !(layer === "WORKSPACE" && workspaceLayerMoved(id)),
    );
}

/**
 * 该资源在资源区的默认层：声明过的默认层仍然可见就用它，否则退到剩下层里的第一层。
 *
 * <p>为什么不是直接 `defaultLayer`：mcp 与 skills 的声明默认层都是 WORKSPACE（已迁），
 * 继续落 WORKSPACE 会指向一个已经不存在的页签。mcp 的 layerRules 只有 WORKSPACE + INSTANCE
 * ⇒ 退到 INSTANCE；skills 声明顺序是 USER → WORKSPACE → INSTANCE，filter 掉 WORKSPACE 后
 * 首项是 USER ⇒ 退到 USER。</p>
 */
export function defaultLayerForResource(id: ResourceId): ResourceLayer {
    const def = resourceDef(id);
    const visible = visibleLayersForResource(id);
    if (visible.length === 0) return def.defaultLayer;
    return visible.includes(def.defaultLayer) ? def.defaultLayer : visible[0];
}

export function resourceLayerRule(
    id: ResourceId,
    layer: ResourceLayer,
): ResourceLayerRule | undefined {
    return resourceDef(id).layerRules.find((rule) => rule.layer === layer);
}

/**
 * `?layer=` 的解析：认得（大小写不敏感）就用它，认不得/缺省就落到该资源的默认层。
 *
 * <p>为什么**不**在非法值上 404：层 tab 是本页的主要交互，手输 `?layer=user` 或复制到小写写法
 * 都该落在正确的层，而不是给一张 404。资源 id 非法才 404（路由段不匹配）。</p>
 *
 * <p>task-145 / DSD-1511：已迁层（WORKSPACE 且 `workspaceLayerMoved`）不再是合法值 ——
 * 旧深链 `?layer=WORKSPACE` 与「该层不存在」同等对待，一律落 `defaultLayerForResource`，
 * 也就是**静默回落**而不是指路卡（MVP 前不留「请到别处」空壳）。</p>
 */
export function resolveResourceLayer(id: ResourceId, raw: unknown): ResourceLayer {
    const visible = visibleLayersForResource(id);
    const fallback = defaultLayerForResource(id);
    if (typeof raw !== "string") return fallback;
    const upper = raw.trim().toUpperCase();
    return visible.some((layer) => layer === upper) ? (upper as ResourceLayer) : fallback;
}

/** 资源模块的默认资源：凭据。私人记事本只是个人资源子项，不得抢占模块首页。 */
export const DEFAULT_RESOURCE_ID: ResourceId = "credentials";

/** 资源页路径（不带层）：`/resources/credentials`。层在 `?layer=`，不进路径段。 */
export function resourcePath(id: ResourceId): string {
    return `${RESOURCES_ENTRY_PATH}/${id}`;
}

/** 资源页 + 具体层的深链：`/resources/credentials?layer=USER`。 */
export function resourceLayerPath(id: ResourceId, layer: ResourceLayer): string {
    return `${resourcePath(id)}?layer=${layer}`;
}

/** 资源模块的默认落点（= 凭据 · 我的层，与 GlobalRail 第三入口同源）。 */
export function defaultResourcePath(): string {
    return resourceLayerPath(DEFAULT_RESOURCE_ID, resourceDef(DEFAULT_RESOURCE_ID).defaultLayer);
}

/**
 * 已迁回**工作区设置**的资源（D-1432 / task-41，是 D-1023 / task-209 的反向裁定）。
 *
 * <p>只搬 **WORKSPACE 这一层**：MCP 与技能的「本工作区」层改由
 * /workspace/:id/settings?tab=&lt;id&gt; 承载，其余层（实例 / 个人）仍在资源区。</p>
 *
 * <p>为什么是一个常量而不是散在组件里的判断：写成多份判断就会像 task-209 那样
 * 「文案与权限各自漂移」。这份清单是唯一出处。</p>
 *
 * <p><b>task-145 / DSD-1511 之后只剩一个消费者</b>：`visibleLayersForResource`（页签来源）
 * 与 `defaultLayerForResource`（默认层回落）。原先的指路页（`WorkspaceLayerMovedNotice`）、
 * 工作区设置 `?tab=` 指路块、工作区资源页内联提示已全部删除。**清单本身不能删**：后端
 * WORKSPACE 实体仍在、`layerRules` 是真话，删掉这个常量就没有任何地方记录「这一层已搬到哪里」，
 * 将来再搬一层会重新长出散判断。</p>
 */
export const WORKSPACE_SETTINGS_RESOURCE_IDS = ["mcp", "skills"] as const;
export type WorkspaceSettingsResourceId = (typeof WORKSPACE_SETTINGS_RESOURCE_IDS)[number];

export function isWorkspaceSettingsResource(id: ResourceId): id is WorkspaceSettingsResourceId {
    return (WORKSPACE_SETTINGS_RESOURCE_IDS as readonly string[]).includes(id);
}

/**
 * 该资源的「本工作区」层是否已迁到工作区设置 —— **只有真正存在 WORKSPACE 层的资源**才可能为真
 * （knowledge 的 layerRules 为空，永远不会被这条判据命中，这是派生结果而非白名单）。
 */
export function workspaceLayerMoved(id: ResourceId): boolean {
    return isWorkspaceSettingsResource(id) && layersForResource(id).includes("WORKSPACE");
}

export interface SettingsNavItem {
    id: string;
    labelKey: string;
    path: string;
    /** 缺口项：只显示但标「缺口」，不伪装成可用入口（design.md §3.2 / G1/G3）。 */
    gap?: boolean;
}

/**
 * 后端能力缺口代码：**唯一来源**是 `internal/A03-xihe/docs/resource-layer-permission-audit.md` §F
 * （G1–G7，逐条有现状证据）。前端只引用代码与一句话说明，不据此删入口——
 * 用户 2026-11-10 裁定 D7：**留位标缺口，不隐藏**（隐藏会让人以为能力不存在）。
 *
 * <p><b>R20（task-43，2026-11-13）：`G4` 一码两义已拆成 `G4a`/`G4b`</b>，来源见
 * `resource-layer-permission-audit.md:198-201`（该节自己写着「如后续要区分，建议改用 G4a/G4b」）。
 * 拆的理由不是好看：同一个码同时指两件事，下一个人按 §F 对账时必然判 UI 不符。</p>
 *
 * <ul>
 *   <li><b>`G4a` = 工具无注册实体 / 无 CRUD</b> —— <b>仍开</b>。CP 没有 `tools` 表
 *       （迁移里 `CREATE TABLE tools` 0 命中），工具来自 Runtime handler + MCP 发现，
 *       只有分类表 `tool_faces`（`V15__policy_rules_and_tool_faces.sql:42`；
 *       其 scope 也只有 instance/workspace，见同文件 `:53` = 另一条 `G5`）。</li>
 *   <li><b>`G4b` = 智能体无用户级创建入口</b> —— <b>已关闭（2026-11-12，PLAN-0750 M1/M3），
 *       码位保留、不得复用</b>。用户级创建已落地：端点 `AgentPrincipalController.java:122`
 *       （`POST /api/v1/agent-principals`，只要求 `isAuthenticated()`），门是 `CREATE_OWN_AGENT`
 *       （`PermissionAtomCatalog.java:157-160` 明确写「user-level agent-principal creation with
 *       owner = actor and no Workspace binding」），UI 的唯一创建入口在组织成员页，复用同一条
 *       `POST /api/v1/agent-principals`，不再有第二个创建 helper 或设置页创建表单。
 *       ⇒ <b>今天再拿 `G4b` 标任何入口，等于说「后端缺」而后端已经有了</b>；它留在联合类型里
 *       只为「这个码曾经指什么、为什么关掉」可查，并防别人把 `G4b` 重新赋给新缺口。</li>
 * </ul>
 *
 * <p>写新的缺口引用时：**禁止**再用不带 `a`/`b` 后缀的裸码（它曾叫 `G4`，一码两义正是 R20 的成因）；用 `G4a`/`G4b` 前先读
 * 上面两条现状，并确认 §F 没有把该条关掉。</p>
 */
export type BackendGap = "G1" | "G2" | "G3" | "G4a" | "G4b";

/**
 * 「资源」组的条目（不是配置域，走 `/settings/<name>` 或缺口说明）。
 *
 * <p>缺口项**没有 path**：点击不跳转、不给 404，弹出说明（与 mock v2 的
 * `blockedNoticeTitle/Body` 同一种做法：说明 + 不跳转 + 可关闭）。</p>
 */
export interface ResourceNavItem {
    id: string;
    labelKey: string;
    /** 左栏分组 id；`resourceGroups()` 从 `ResourceDef.navGroup` 透传。 */
    navGroup: ResourceNavGroupId;
    /** 真实入口路径；缺口资源也指向可读的解释页，不留下可访问但无入口的死页。 */
    path?: string;
    /** 缺口代码（空数组 = 通用缺口，audit §F 未单列，说明文字里写清缺什么）。 */
    gaps?: BackendGap[];
    /** 缺口说明 i18n key：一句话说清「缺什么 + 后端现状」。 */
    gapNoteKey?: string;
    /** 进入门槛声明，口径同 `ResourceDef.layerRules`（只许 CP 守卫原文）；左栏不据此置灰。 */
    layerRules?: readonly ResourceLayerRule[];
}

/**
 * PLAN-0772 M2：资源模块的左栏条目（一资源一条目，层由页内 tab 表达）。
 *
 * <p>为什么合并成一份：搬出 /settings 后，实例层与用户层的两组条目不再是「两层各自一组」，
 * 而是**同一资源的两个 tab**（凭据 3 层 / MCP 2 层 / 技能 3 层 / 智能体 2 层）。留着两份分组
 * 会让「凭据」在左栏出现两次（task-88 修掉的重名病会以另一种形式回来）。</p>
 *
 * <p>缺口资源（knowledge）也有 path：左栏可进入缺口说明页，但仍带「暂不可用」标记，
 * 避免把解释页伪装成可管理资源。</p>
 */
export function resourceGroups(): ResourceNavItem[] {
    return RESOURCE_DEFS.map((def) => ({
        id: def.id,
        labelKey: def.labelKey,
        navGroup: def.navGroup ?? "resources",
        path: resourcePath(def.id),
        gaps: def.gaps,
        gapNoteKey: def.gapNoteKey,
    }));
}

/**
 * task-1686：资源模块左栏的**完整**条目（实体资源 + 工具面）。
 *
 * <p>与 `resourceGroups()` 分开：`resourceGroups()` 是资源实体清单（预览稿、资源矩阵测试与
 * 工作区资源页都按「四个资源」消费它）；内置工具没有资源实体，只应出现在资源模块左栏。
 * 两个函数共用同一份 `ResourceDef` 解析，避免为工具面再手写一条路径。</p>
 */
export function resourceNavGroups(): ResourceNavItem[] {
    return RESOURCE_PAGE_DEFS.map((def) => ({
        id: def.id,
        labelKey: def.labelKey,
        navGroup: def.navGroup ?? "resources",
        path: resourcePath(def.id),
        gaps: def.gaps,
        gapNoteKey: def.gapNoteKey,
    }));
}

export { instanceOpsGroups, settingsPageTitleKey } from "./settingsOpsGroups";
export type { SettingsNavGroup } from "./settingsOpsGroups";
