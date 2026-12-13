/**
 * ui-mock-shot 的画布/视口/shot CSS 常量与 SHOTS 批次定义。
 *
 * <p>由 `ui-mock-shot.mjs` 拆分而来。
 */
/** 画布契约尺寸：1920x1080（AGENTS.md 规定的最小交付尺寸）。 */
export const CANVAS = { width: 1920, height: 1080 };
/** 视口要留出画布外的 chrome 余量，否则 scale < 1 会缩图。 */
export const VIEWPORT = { width: 2000, height: 1400 };

/**
 * 截图环境的注入样式（只作用于截图，不改仓库代码）：
 * 1. 画布固定 1080 高，但页面按浏览器窗口高排版 ⇒ 超出部分被画布 overflow-hidden 静默吃掉（实测 320 px）。
 * 2. 内容列在真实产品里是滚动的，mock 里是 overflow-hidden ⇒ 长页第二屏拍不出来。
 * 3. 动画/过渡/光标闪烁会让连拍出现两态，sha 自校验必然失败。
 * 4. 页面级滚动条周期性出现/消失会把画布推 1~5 px，整帧像素都变（实测 scrollWidth 1990 / clientWidth 2000）。
 */
export const SHOT_CSS = [
    "[data-mock-canvas] > *:first-child { height: 1080px !important; min-height: 0 !important; }",
    '[data-mock-canvas] [class*="min-h-svh"], [data-mock-canvas] [class*="h-svh"], [data-mock-canvas] .h-screen, [data-mock-canvas] .min-h-screen { height: 1080px !important; min-height: 0 !important; }',
    "[data-mock-canvas] .min-h-0.flex-1.overflow-hidden { overflow-y: auto !important; }",
    "[data-mock-canvas] * { transition: none !important; animation: none !important; caret-color: transparent !important; }",
    "[data-mock-canvas] { scrollbar-width: none !important; }",
    "html, body { overflow: hidden !important; scrollbar-width: none !important; }",
    "*::-webkit-scrollbar { width: 0 !important; height: 0 !important; }",
].join("\n");

/**
 * fullPage（单页整图）变体：**不钉 1080 高** —— 前三行是把整屏画布压到 1080 的钳制，
 * 单页长图要的是内容真实高度。只保留「动画/光标/滚动条」三条稳定化规则。
 */
export const SHOT_CSS_FULL = [
    "[data-mock-canvas] * { transition: none !important; animation: none !important; caret-color: transparent !important; }",
    "[data-mock-canvas] { scrollbar-width: none !important; }",
    "html, body { overflow: hidden !important; scrollbar-width: none !important; }",
    "*::-webkit-scrollbar { width: 0 !important; height: 0 !important; }",
].join("\n");

/**
 * 交付镜头：**真产品页面**。旧静态稿入口与场景屏已删除，
 * 每个镜头都必须声明 `app: true` 与真实 `path`。
 */
export const SHOTS = [
    // 交付对象是**真产品页面**（真路由 + 真组件），
    // 图只作审计留证。整窗 = 设置默认落地页（实例层第一个域），1920×1080 整屏。
    { id: "01", name: "window", path: "/settings", app: true },
    // llm-provider 取用户层：实例层只展示默认身份 + 「实例层不管理连接」，用户层才是连接管理主界面。
    { id: "02", name: "llm-provider", path: "/settings/user/llm-provider", app: true },
    {
        id: "03",
        name: "agent-runtime",
        path: "/settings/instance/agent-runtime",
        app: true,
        expand: "[data-testid=config-domain-agent-runtime] button",
    },
    {
        id: "04",
        name: "context-policy",
        path: "/settings/instance/context-policy",
        app: true,
        expand: "[data-testid=config-domain-context-policy] button",
    },
    {
        id: "05",
        name: "logging",
        path: "/settings/instance/logging",
        app: true,
        expand: "[data-testid=config-domain-logging] button",
    },
    {
        id: "06",
        name: "user-preference",
        path: "/settings/user/user-preference",
        app: true,
        expand: "[data-testid=config-domain-user-preference] button",
    },
    // 第 7 张：实例层 embedding 面板显示真实 profile 解析结果
    // （嵌入连接 / 模型 / 维度 / 生效层 / 模型来源 + 生效来源表），无需展开分组。
    { id: "07", name: "embedding", path: "/settings/instance/embedding", app: true },
    // 实例层三资源页（真路由 + 真组件；数据来自 preview/mock 的 /instance/* 端点，
    // 见 data/instanceResources.ts）。左栏入口也在真组件里渲染，所以图能同时证明「导航项存在」。
    // 资源面已搬出 /settings；实例层是页内 tab（`?layer=INSTANCE`），不是独立路径段。
    {
        id: "08",
        name: "resources-credentials",
        path: "/resources/credentials?layer=INSTANCE",
        app: true,
    },
    // 资源区的智能体页已摘除（旧 URL 302 到设置区独立页）⇒ 09 拍新家。
    {
        id: "09",
        name: "settings-instance-agents",
        path: "/settings/instance/agent-principals",
        app: true,
    },
    { id: "10", name: "resources-mcp", path: "/resources/mcp?layer=INSTANCE", app: true },
    // 实例层技能页。11 = 列表 + 「导入技能」入口（持有 MANAGE_SKILL_LIBRARY ⇒ 可点）；
    // 12 = 点开导入对话框（expand 点的是真按钮，弹的是真 Dialog，不是静态壳）。
    {
        id: "11",
        name: "resources-skills",
        path: "/resources/skills?layer=INSTANCE",
        app: true,
        // 等统一技能列表渲染——异步技能行落地前后列表高度不同，会推整页。
        waitFor: '[data-testid="skills-resource-view"]',
    },
    {
        id: "12",
        name: "skills-import-dialog",
        path: "/resources/skills?layer=INSTANCE",
        app: true,
        expand: "[data-testid=skills-import]",
    },
    // 全局条双态。
    // 13 = **折叠态**（56px）—— 「折叠态悬停打开二级菜单」通道已删除
    //      ⇒ 这张图现在**只有折叠态本身**，不再有菜单；
    //      折叠态的菜单证据改由 `e2e/mock/global-rail-dual-state.spec.ts` 的「点 chevron 后出现」
    //      承担（jsdom 与截图都替代不了点击通道的真浏览器验证）。
    //      **在册基线仍是旧图**（图里还有那个菜单）：基线重拍属另一批，不在本脚本改动范围内
    //      ⇒ 本脚本只改注释与语义，图留在基线批次一起重拍；在那之前对 13 号的判据是"已知过期"，
    //      不要拿它当"折叠态有悬浮菜单"的证据。
    // 14 = **展开态**（图标 + 文字）+ 点开的「设置」二级菜单 —— 双态控件（`global-rail-toggle`）
    //      与「一级模块 = 菜单入口」两件事同屏（点击通道，与折叠态无关）。
    // ⚠️ 13 依赖**新 context 的默认折叠态**，顺序不能与 14 颠倒（14 会把状态写成展开并留在
    //    localStorage 里）；`--only 13,14` 按本顺序为真，倒序拍会得到两张展开图。
    {
        id: "13",
        name: "global-rail-collapsed",
        path: "/settings/user/llm-provider",
        app: true,
        hover: "[data-testid=global-rail-module-resources]",
    },
    {
        id: "14",
        name: "global-rail-expanded",
        path: "/settings/user/llm-provider",
        app: true,
        expand: ["[data-testid=global-rail-toggle]", "[data-testid=global-rail-menu-settings]"],
        // 菜单是**点击打开**的受控浮层：点完把指针挪到内容区空白处不会关菜单，但 `keepPointer`
        // 仍然保留 —— 它证明的是「指针停在触发器上时菜单不被任何指针逻辑关掉」（指针通道删掉
        // 指针通道后这条更强：现在没有任何计时器能关它）。
        keepPointer: true,
    },
    // 组织成员页（全局模块 `/members`，真路由真组件）。
    // 15 = 首屏 —— 懒加载只发首个 `GET /org-units`（根节点未展开，图里没有子级）；
    // 16 = 展开「研发部」并选中 ⇒ 右侧成员表出现（「含下级」默认开 ⇒ 子单元的人也在，
    //      「所在单元」列显示各自**实际**单元，fixture 见 preview/mock/data/orgUnits.ts）。
    // 两张图同时覆盖「树 + 列表 + 禁用写面 + 404/403 文案位置」的静态元素自审。
    {
        id: "15",
        name: "org-members-tree",
        path: "/members",
        app: true,
        // 等到树节点真的落地再拍：冷启动首批模块要现转译，见 `shootOne` 里 waitFor 的实测记录。
        // 等树节点落地：成员与实例智能体已合并到同一列表，不再有独立的智能体卡片。
        waitFor: ["[data-testid=org-tree-label-ou-rd]"],
        // 显式前置 rail 展开态（shootOne 幂等 ensure，判 localStorage.open SSOT）——
        // 消除「镜头 14 点 rail-toggle 持久化、整批共用 context 携带」导致的 subset/full 态差。
        rail: "expanded",
    },
    {
        id: "16",
        name: "org-members-selected",
        path: "/members",
        app: true,
        // 等树节点落地：成员与实例智能体已合并到同一列表，不再有独立的智能体卡片。
        waitFor: ["[data-testid=org-tree-label-ou-rd]"],
        // 显式前置 rail 展开态（shootOne 幂等 ensure，判 localStorage.open SSOT）——
        // 消除「镜头 14 点 rail-toggle 持久化、整批共用 context 携带」导致的 subset/full 态差。
        rail: "expanded",
        // 三步：展开研发部 → 展开平台组（子单元的名字进注册表，「所在单元」列才不会退化成 id）
        // → 选中研发部。展开是**真点击**，所以第二级懒加载也在图里被证一次。
        expand: [
            "[data-testid=org-tree-toggle-ou-rd]",
            "[data-testid=org-tree-toggle-ou-platform]",
            "[data-testid=org-tree-label-ou-rd]",
        ],
    },
    // **详情抽屉**双态 —— 16 号只证「列表里有这一行」，抽屉里的判据
    // （两段角色 / 「未展示 ≠ 无权限」）此前没有任何一张图能证。
    // 两条都必须声明 `waitFor`：冷启动第一批 app 镜头会拍到半挂载（实测），
    // 而 `--extra-shot` **没有** waitFor 字段 ⇒ 这类镜头只能进 SHOTS。

    // ⚠️ 两态覆盖的是**不同段落**：AGENT 态的段①（工作区成员角色）**不加载**
    // （`OrgMemberDetailSheet.vue:77` 的 `memberKind !== "human"` 直接 return —— agent principal
    // 不是 workspace member）。拿 HUMAN 图去证 AGENT 的段① 会得出「AGENT 也有角色」的错误结论。
    {
        id: "17",
        name: "org-members-detail-human",
        path: "/members",
        app: true,
        // 等树节点落地：成员与实例智能体已合并到同一列表，不再有独立的智能体卡片。
        waitFor: ["[data-testid=org-tree-label-ou-rd]"],
        // 显式前置 rail 展开态（shootOne 幂等 ensure，判 localStorage.open SSOT）——
        // 消除「镜头 14 点 rail-toggle 持久化、整批共用 context 携带」导致的 subset/full 态差。
        rail: "expanded",
        // 展开研发部 → 选中研发部（「含下级」默认开 ⇒ 张安那一行在列表里）→ 点行开抽屉。
        // 点的是行内**按钮** `org-member-open-<memberId>`（`OrgUnitMemberList.vue:165-170`）：
        // 行 `<tr>`（`org-member-row-*`）**没有** click handler，点行中心只会命中「所在单元」单元格
        // —— 实测点 <tr> 拍出来的图与不点的 16 号**逐字节相同**（同一 sha 44570 B），即「点了但抽屉没开」。
        expand: [
            "[data-testid=org-tree-toggle-ou-rd]",
            "[data-testid=org-tree-label-ou-rd]",
            "[data-testid=org-member-open-mock-user]",
            // 段① **不是自动加载**：它按代价上限设计成「用户点了才查」（`WORKSPACE_PROBE_CAP=5`，
            // 逐个工作区拉成员表 = N 次请求）。所以这里必须真的点一下「查询工作区角色」，否则图里
            // 段① 恒是空态「已查 0 个工作区」——第一版就是这么拍的，会被读成「他没有角色」。
            "[data-testid=org-member-detail-workspace-role-load]",
            // 然后等行真的落地（每步 waitForAttached 最多 15 s，对容器点击是空操作）。
            "[data-testid=org-member-detail-workspace-role-rows]",
            "[data-testid=org-member-detail-access-role-rows]",
        ],
    },
    {
        id: "18",
        name: "org-members-detail-agent",
        path: "/members",
        app: true,
        // 等树节点落地：成员与实例智能体已合并到同一列表，不再有独立的智能体卡片。
        waitFor: ["[data-testid=org-tree-label-ou-rd]"],
        // 显式前置 rail 展开态（shootOne 幂等 ensure，判 localStorage.open SSOT）——
        // 消除「镜头 14 点 rail-toggle 持久化、整批共用 context 携带」导致的 subset/full 态差。
        rail: "expanded",
        // 多一步展开平台组：代码智能体在平台组下，「所属单元」取的是树节点注册表里的名字，
        // 不展开就会退化成 id（16 号镜头同款理由，见上一条注释）。
        expand: [
            "[data-testid=org-tree-toggle-ou-rd]",
            "[data-testid=org-tree-toggle-ou-platform]",
            "[data-testid=org-tree-label-ou-rd]",
            "[data-testid=org-member-open-ap-codebot]",
            // 同理：等智能体态的两段真的挂上（深链选择器要 listWorkspaces 回来才渲染）。
            "[data-testid=org-member-detail-access-role-agent]",
            "[data-testid=org-member-detail-agent-open]",
        ],
    },
    // 环境页（真路由 + 真组件）。workspaceId 必须用 mock 夹具里那个真 uuid
    // （`MOCK_WORKSPACE.id`），否则工作区外壳校验不过、图拍成错误态。
    // 判据 2 只需要默认态（storageBackend=host_directory / storageMode=direct_attach）；
    // 「托管副本冻结提示」是另一态，靠 `XIHE_UI_MOCK_ENV_STORAGE_MODE=managed_import`
    // **另起一次调用**拍（env 是进程级，同一批里只能一种状态；manifest 的 `env` 字段记录它）。
    {
        id: "19",
        name: "workspace-environment",
        path: "/workspace/9f8e7d6c-5b4a-4321-8fed-cba987654321/environment",
        app: true,
        waitFor: "[data-testid=workspace-environment-storage-backend]",
    },
];

/**
 * `app: true` 的镜头拍的是**真路由真组件**，而真页面要求已登录（`auth` 只认 localStorage 的
 * `xihe-token`）。不塞这个值，1920×1080 拍到的是 `/login` —— 2026-11-12 实测：08/09/10/11
 * 四张的 sha 全是 `78967385176d93d7`（同一张登录页），这属于"四张图长得一模一样"的硬故障，
 * 靠肉眼比对才发现。token 值必须是 mock 中间件认的那个（`/auth/me` 会回带 capabilities 的用户）。
 */
