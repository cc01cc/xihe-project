import { describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import type { RouteLocationNormalizedLoaded } from "vue-router";
import { LAYER_DOMAINS } from "../../../stores/config";
import { instanceOpsGroups, navItemsForLayer } from "../../../lib/settingsIa";
import SettingsSidebar from "../SettingsSidebar.vue";
import { SidebarMenuButton } from "@/components/ui/sidebar";

/**
 *  / V15：左栏 = 层内二级。
 *
 * 这三条用例锁的是**权限面**与**矩阵**：实例块是否出现只看 cap:instance:admin 能力位，
 * presets 项只看 MANAGE_ROLES 原子；矩阵必须是 12 / 9 个域。这些数一旦被"顺手改一下"，
 * 用户报过的「域比层高 / 两层不对称」就会复发。
 *
 * （合页不合域）之后，**条目数 ≠ 域数**：三个模型域在左栏折成一个组条目
 * （12 → 10、9 → 7）。所以这里的判据拆成两句 —— 矩阵数（防合并域）+ 派生条目数
 * （防把组折叠去掉），两个都从 settingsIa / stores 求值，不写死"10 / 7"。
 */
const state = {
    capability: true,
    canManageRoles: true,
    layer: "instance" as string | undefined,
    domain: "" as string,
    path: "/settings/instance/rag",
    metaLayer: true,
};

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<(location: unknown) => Promise<void>>(),
        replace: vi.fn<(location: unknown) => Promise<void>>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    useRoute: () =>
        ({
            name: "settings-instance-domain-rag",
            path: state.path,
            params: {},
            query: {},
            hash: "",
            fullPath: state.path,
            matched: [],
            meta: {
                ...(state.metaLayer ? { settingsLayer: state.layer } : {}),
                settingsDomain: state.domain,
            },
        }) as unknown as RouteLocationNormalizedLoaded,
    RouterLink: {
        props: { to: { type: [String, Object], required: false, default: "" } },
        template: "<a :to='String(to)' :data-to='String(to)'><slot /></a>",
    },
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        get hasInstanceAdminCapability() {
            return state.capability;
        },
        get canManageRoles() {
            return state.canManageRoles;
        },
        ensureSelfPermissions: () => Promise.resolve(true),
    }),
}));

const messages = {
    "zh-CN": {
        catalog: {
            navLabel: "UI 组件目录",
        },
        files: {
            storage: { title: "文件存储" },
        },
        settings: {
            authorizationOverview: { title: "授权总览" },
            commandk: { trigger: "搜索设置项" },
            groupAgentConfig: "智能体配置",
            groupModelConfig: "模型配置",
            domainLlmProvider: "模型与连接",
            domainContextPolicy: "上下文策略",
            domainEmbedding: "向量与索引",
            domainRag: "检索增强（RAG）",
            domainAgentRuntime: "智能体运行时",
            domainAgentProfile: "智能体画像",
            domainUserPreference: "用户偏好",
            domainLogging: "日志",
            domainApprovalPolicy: "审批策略",
            domainAgentTemplates: "智能体模板",
            domainJobPolicy: "任务策略",
            domainProviderEgress: "Provider 出站",
            ia: {
                navBrowserTools: "浏览器工具",
                navLabel: "设置分组导航",
                layerInstance: "实例配置",
                layerUser: "用户配置",
                layerWorkspaceDefault: "默认配置",
                entryCount: "{count} 个入口",
                groupDomains: "域",
                groupOps: "实例运维",
                groupSecurity: "安全与权限",
                navMonitoring: "监控",
                navData: "数据",
                navNetworkProxy: "网络代理",
                navToolFaces: "工具分类",
                navConfigLocks: "配置锁定",
                navPresets: "授权预设与授权",
                navAudit: "审计日志",
                groupInstanceResources: "实例资源",
                groupMyResources: "我的资源",
                resourceAgents: "平台智能体",
                resourceMcp: "MCP 服务器",
                resourceCredentials: "凭据",
                resourceKnowledge: "知识库",
                resourceSkills: "技能",
                resourceAgentPrincipals: "智能体主体",
                resourceMyCredentials: "我的凭据",
                resourceKnowledgeMcp: "知识库 · MCP",
                backendGapBadge: "后端缺口 {code}",
                backendGapBadgeGeneric: "后端缺口",
                backendGapHint: "灰显条目为后端缺口，暂不可用；悬停可查看说明。",
                gapNoteKnowledge:
                    "知识库目前只能按工作区访问：控制面没有可管理的知识库实体，只有 4 个按工作区分区的接口，所以这里没有可管理的「库」。",
                gapNoteMcp:
                    "MCP 服务器由实例管理员在资源区的「工具 → MCP」统一注册；没有个人层注册入口。",
            },
        },
    },
};

function mountSidebar(
    layer: string | undefined,
    domain = "",
    options: { path?: string; metaLayer?: boolean } = {},
) {
    state.layer = layer;
    state.domain = domain;
    state.path = options.path ?? "/settings/instance/rag";
    state.metaLayer = options.metaLayer ?? true;
    const i18n = createI18n({ legacy: false, locale: "zh-CN", messages });
    return mount(SettingsSidebar, { global: { plugins: [i18n] } });
}

describe("SettingsSidebar", () => {
    it("shows Ctrl K on non-macOS platforms", () => {
        const wrapper = mountSidebar("instance", "rag");
        expect(wrapper.get('[data-testid="settings-commandk-trigger"]').find("kbd").text()).toBe(
            "Ctrl K",
        );
        wrapper.unmount();
    });

    it("shows both layers for an instance admin with 9 + 5 entries", async () => {
        state.capability = true;
        state.canManageRoles = true;
        const wrapper = mountSidebar("instance", "rag");
        // 并域后矩阵 = 实例 8 域 / 用户 5 域； 加 provider-egress（导航归安全组）。
        // 判据写两句：谁把域加回来/合并掉，矩阵断言立刻红；谁恢复组折叠，条目数立刻红。
        expect(LAYER_DOMAINS.instance).toHaveLength(9);
        expect(LAYER_DOMAINS.user).toHaveLength(5);
        // 实例导航末尾追加只读组件目录（不是配置域）。
        expect(navItemsForLayer("instance")).toHaveLength(9);
        expect(navItemsForLayer("user")).toHaveLength(5);
        // 左栏改成两个可折叠层分组 —— 当前层默认展开、另一层默认收起。
        expect(wrapper.findAll('[data-testid^="settings-nav-domain-"]')).toHaveLength(9);
        await wrapper.find("#settings-nav-user").trigger("click");
        await flushPromises();
        const links = wrapper.findAll('[data-testid^="settings-nav-domain-"]');
        expect(links).toHaveLength(14);
        // layer 组标题（不是设置组页）：两层都展开 ⇒ 2 个。
        expect(wrapper.findAll('[data-testid="settings-nav-group-primary"]')).toHaveLength(2);
        // 未挂 router 插件时 router-link 是未解析元素，to 以原生属性渲染（组件产出的值仍可断言）
        // 首条是 model-config 域页（合并域）。
        expect(links[0]!.attributes("to")).toBe("/settings/instance/model-config");
        // 实例层末尾是跨区入口「UI 组件目录」。
        expect(links[8]!.attributes("data-testid")).toBe("settings-nav-domain-instance-components");
        expect(links[8]!.attributes("to")).toBe("/components");
        // 实例层 9 条之后是用户层第一条（同样是 model-config）。
        expect(links[9]!.attributes("to")).toBe("/settings/user/model-config");
        //  A 案：选中底色走 `--sidebar-accent` 组，且不再有 2px 左竖条（「半截括号」）。
        expect(links[0]!.classes().join(" ")).toContain("bg-sidebar-accent");
        expect(links[0]!.classes().join(" ")).toContain("text-sidebar-accent-foreground");
        expect(links[0]!.classes().join(" ")).not.toContain("border-l-2");
        // 条目由任意值 13px 收敛到 `text-sm`（14px，--text-sm: 0.875rem）。
        // 为什么不是 text-xs：13px → 12px 会与 14px 层组标题差 2px 反而不成阶，
        // 且用户 2026-11-13 要的是「收敛到既有 token」而不是「全部压到最小档」。
        expect(links[0]!.classes().join(" ")).toContain("text-sm");
        expect(links[0]!.classes().join(" ")).not.toContain("text-[13px]");

        // per-domain id 必须带层 —— 12 实例域与 9 用户域有 9 个同名（model-config /
        // embedding / rag …），不带层会撞 id（getByTestId 在 strict mode 直接抛）。
        expect(links[0]!.attributes("data-testid")).toBe(
            "settings-nav-domain-instance-model-config",
        );
        expect(links[9]!.attributes("data-testid")).toBe("settings-nav-domain-user-model-config");
        expect(new Set(links.map((link) => link.attributes("data-testid"))).size).toBe(14);

        // 运维/安全项有 per-item testid，顺序 = ops(monitoring,data) +
        // security(browser-tools,file-storage,network-proxy,provider-egress,config-locks,presets,audit,authorization-overview)。
        // `authorization-overview`（授权总览）加在安全组**末尾** —— 恒显、不受
        // MANAGE_ROLES 门控（它只读登录者自己的 `/me/permissions` 与自我 explain），
        // 所以它是唯一一条「有无该原子都在」的安全项；本断言钉的是**全权档 9 条**。
        const ops = wrapper.findAll('[data-testid^="settings-nav-ops-"]');
        expect(ops.map((item) => item.attributes("data-testid"))).toEqual([
            "settings-nav-ops-monitoring",
            "settings-nav-ops-data",
            "settings-nav-ops-browser-tools",
            "settings-nav-ops-file-storage",
            "settings-nav-ops-network-proxy",
            "settings-nav-ops-provider-egress",
            "settings-nav-ops-config-locks",
            "settings-nav-ops-presets",
            "settings-nav-ops-audit",
            "settings-nav-ops-authorization-overview",
        ]);
        expect(ops.map((item) => item.attributes("to"))).toEqual([
            "/settings/monitoring",
            "/settings/data",
            "/settings/browser-tools",
            "/settings/file-storage",
            "/settings/network-proxy",
            "/settings/instance/provider-egress",
            "/settings/config-locks",
            "/settings/presets",
            "/settings/audit",
            "/settings/authorization-overview",
        ]);
    });

    it("hides instance domains/resources without the capability and no atom (fail-closed)", () => {
        state.capability = false;
        state.canManageRoles = false;
        const wrapper = mountSidebar("user", "rag");
        expect(wrapper.findAll('[data-testid="settings-nav-group-primary"]')).toHaveLength(1);
        // 用户层并域后 5 域，一域一条。
        expect(LAYER_DOMAINS.user).toHaveLength(5);
        expect(wrapper.findAll('[data-testid^="settings-nav-domain-"]')).toHaveLength(5);
        expect(wrapper.text()).not.toContain("配置锁定");
        // 域 + 实例资源整段不渲染 ⇒ ops/安全项也一个都不在（不是靠文案判断）。
        expect(wrapper.findAll('[data-testid^="settings-nav-ops-"]')).toHaveLength(0);
    });

    /**
     * 404 兜底路由故意不写 `meta.settingsLayer`（`router/index.ts:470-478`），
     * 此时层身份必须与 `SettingsLayout` 一样按 `settingsLayerForPath(route.path)` 推导。
     *
     * <p>修前 `activeLayer` 无 meta 就写死 `instance`：`/settings/user/logging` 的层标题在
     * Layout 里写着「用户」，左栏却把 `userOpen` 置 false ⇒ reka `CollapsibleContent` 卸载
     * 用户层，`settings-nav-domain-user-model-config` 不在 DOM（run7 `settings-ia-redirects:181` 失败）。</p>
     */
    it("derives the layer from path when 404 fallback route has no meta.settingsLayer", async () => {
        state.capability = true;
        state.canManageRoles = true;
        const wrapper = mountSidebar(undefined, "", {
            path: "/settings/user/logging",
            metaLayer: false,
        });
        await flushPromises();

        // 用户层默认展开 ⇒ 用户层条目在 DOM；若仍回落 instance，这些条目会被 CollapsibleContent 卸载。
        expect(wrapper.find("#settings-nav-user").exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-nav-domain-user-model-config"]').exists()).toBe(
            true,
        );
        // 实例层同时收起（不是「两层都展开」的假绿）：实例域条目不在 DOM。
        expect(wrapper.find('[data-testid="settings-nav-domain-instance-rag"]').exists()).toBe(
            false,
        );
        wrapper.unmount();
    });

    /**
     *  第三条分叉：「能力位与 MANAGE_ROLES 皆无」时实例段**整段不渲染**。
     *
     * <p>为什么这条值得单独钉：`SettingsSidebar.vue:343` 的 `v-if="canSeeInstanceLayer || canSeeInstanceOps"`
     * 是左栏唯一的「整段消失」分叉（:133 `canSeeInstanceLayer = auth.hasInstanceAdminCapability`、
     * :140 `canSeeInstanceOps = canSeeInstanceLayer || auth.canManageRoles`）。它此前只被
     * "fail-closed" 用例顺带覆盖过一次条目数，没有正面判据 —— 将来谁把这个 `||` 改成 `&&`
     * 或去掉一个操作数，就会给「没有任何实例权限的人」画出一个点进去必然 403 的层组。</p>
     *
     * <p><b>三档语义差（改这里之前先读）</b>：
     * 17 = instance-admin（能力位 + MANAGE_ROLES）→ 域 8 条 + ops/安全 9 条（本文件首例）；
     * 16 = atom-only（**有** MANAGE_ROLES、无能力位）→ 可见 ops/安全 8 条 + 徽标 16；
     * 「皆无」= 实例段整段不渲染 ⇒ **不存在 16 这个可见值**（16 只是 `instanceEntryCount` 的
     * 未渲染计算值：8 域条目 + 8 个不被能力位/权限门挡掉的 ops/安全项）。</p>
     */
    it("renders no instance section at all when the capability and MANAGE_ROLES are both absent", () => {
        state.capability = false;
        state.canManageRoles = false;
        const wrapper = mountSidebar("user", "rag");

        // 正向对照（必须先证明侧栏本身画出来了，否则「整段不渲染」在整侧栏挂掉时也会绿）：
        expect(wrapper.find('[data-testid="settings-sidebar"]').exists()).toBe(true);
        expect(wrapper.findAll('[data-testid^="settings-nav-domain-"]')).toHaveLength(5);

        // 判据取**段判据**而不是徽标：这个 v-if 分支里唯一的锚点是它的组头（组头只在段渲染时存在；
        // 两层的组头共用同一个 testid ⇒ 只剩 1 个 = 实例段整段不在），外加 e2e 用的 id 锚点。
        expect(wrapper.findAll('[data-testid="settings-nav-group-primary"]')).toHaveLength(1);
        expect(wrapper.find("#settings-nav-instance").exists()).toBe(false);
        // 兜底否定：段内任何可见条目都不许漏出来（不是靠文案判断）。
        expect(wrapper.findAll('[data-testid^="settings-nav-ops-"]')).toHaveLength(0);
    });

    //  case 3：atom-only（有 MANAGE_ROLES、无 cap:instance:admin）
    // 必须仍看到 presets 入口 —— 修复前实例层整段被能力位遮住，该用例即当时真栈失败面。
    it("keeps the presets entry visible for an atom-only user (no capability)", async () => {
        state.capability = false;
        state.canManageRoles = true;
        const wrapper = mountSidebar("user", "rag");
        // 域与实例资源仍按能力位隐藏。
        expect(wrapper.findAll('[data-testid^="settings-nav-domain-instance-"]')).toHaveLength(0);
        // 当前层是用户层 ⇒ 实例组默认收起；ops/安全组的可见性要在展开之后判。
        await wrapper.find("#settings-nav-instance").trigger("click");
        await flushPromises();
        // 设置区**不再有资源组** —— 资源整段搬到 `/resources`（第三个顶层入口），
        // 所以「atom-only 用户看不到实例资源」这条现在退化成「谁都看不到」。
        expect(wrapper.findAll('[data-testid="settings-nav-resource-group"]')).toHaveLength(0);
        // 但 ops/安全组里的 presets 项必须渲染。
        expect(wrapper.find('[data-testid="settings-nav-ops-presets"]').exists()).toBe(true);
        // config-locks 走能力位，atom-only 下必须隐藏 —— 证明两组门没有互相污染。
        expect(wrapper.find('[data-testid="settings-nav-ops-config-locks"]').exists()).toBe(false);
        // 审计入口也走能力位，atom-only 下与 config-locks 一起隐藏。
        expect(wrapper.find('[data-testid="settings-nav-ops-audit"]').exists()).toBe(false);
        // 可见条目 = 7（2 ops + 4 恒显安全项 + presets）；徽标 = 9 实例导航 + 7 = 16。
        expect(wrapper.findAll('[data-testid^="settings-nav-ops-"]')).toHaveLength(7);
        expect(wrapper.find('[data-testid="settings-nav-count-instance"]').text()).toContain("16");
    });

    it("资源组已整体搬出设置区（两层都不再渲染任何资源条目）", async () => {
        state.capability = true;
        state.canManageRoles = true;
        const wrapper = mountSidebar("instance", "rag");
        // 实例层当前展开；展开用户层后才能一次看到两层。
        await wrapper.find("#settings-nav-user").trigger("click");
        await flushPromises();
        // 判据是**负数**：搬家后设置区左栏一个资源条目都不该有（残留就是双入口）。
        expect(wrapper.findAll('[data-testid="settings-nav-resource-group"]')).toHaveLength(0);
        expect(wrapper.findAll('[data-testid^="settings-nav-resource-"]')).toHaveLength(0);
        expect(wrapper.findAll('[data-testid^="settings-nav-resource-gap-"]')).toHaveLength(0);
        // 配置域与 ops/安全两组仍在。
        expect(wrapper.find('[data-testid="settings-nav-domain-instance-rag"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="settings-nav-ops-audit"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-nav-ops-network-proxy"]').exists()).toBe(true);
        // 入口计数 = 条目数（不是域数）：实例层 = 9 条目 + 2 运维 + **8** 安全 = **19**。
        // 算式必须可复算（只改数字等于改断言凑绿）：**21 未折叠 − 3 折叠 = 18**
        //  21 = 11 定位域 + 1 组件目录 + 2 运维 + 7 安全；
        //  3 折叠 = 3 模型域折 1 组（−2）+ 2 智能体域折 1 组（−1）。
        //  把「授权总览」加进安全组；后续文件存储设置加入安全组 ⇒ 5 → 6。
        // **三档口径一起看，别与 `e2e/mock/resources-ia.spec.ts` 的 14 混**（那边只给
        // `isInstanceAdmin` 能力位、没有 `MANAGE_ROLES` 原子）：
        //  · 能力位 + MANAGE_ROLES 都在 ⇒ **18**（本用例）
        //  · 有 `isInstanceAdmin`、无 MANAGE_ROLES ⇒ **17**（presets 被权限门隐藏）
        //  · atom-only（**有** MANAGE_ROLES、无 `isInstanceAdmin`）⇒ 徽标仍 **17**、可见条目 **8**
        //  （9 实例导航条目被能力位挡住；ops/安全 8 条可见，config-locks 仍被能力位挡）—— 实测钉在
        //  ": keeps the presets entry visible for an atom-only user" 用例里。
        //  · 两者皆无 ⇒ 实例段**整段不渲染**（能力位与 MANAGE_ROLES 都不在），此时"16"只是
        //  `instanceEntryCount` 的未渲染计算值，**不是任何用户看得到的口径**，别拿它当断言。
        // 与 `src/preview/mock/data.ts` 的 `NAV_COUNTS.instance = 18` **互证**：那边钉的是
        // 配置域与运维安全的总数（18），这边另加跨区组件目录 1 条 ⇒ 折叠后 19。
        // 用户层 = 5 条目。
        // 2 + 5 也从 SSOT 现算：旧写法 `+ 7` 是魔法常数，改一处计数就得回头猜 7 是什么。
        const opsAndSecurityEntryCount = instanceOpsGroups()
            .filter((group) => group.id === "ops" || group.id === "security")
            .reduce((sum, group) => sum + group.items.length, 0);
        const instanceCount = navItemsForLayer("instance").length + opsAndSecurityEntryCount;
        expect(instanceCount).toBe(19);
        expect(wrapper.find('[data-testid="settings-nav-count-instance"]').text()).toContain("19");
        expect(wrapper.find('[data-testid="settings-nav-count-user"]').text()).toContain(
            String(navItemsForLayer("user").length),
        );
    });

    it("gates presets on the MANAGE_ROLES atom while keeping audit visible", () => {
        state.capability = true;
        state.canManageRoles = false;
        const wrapper = mountSidebar("instance", "");
        expect(wrapper.text()).toContain("审计日志");
        expect(wrapper.text()).not.toContain("角色与授权");
        // 语义 testid：权限门断言「这一项有没有渲染」，不靠文案/URL 消歧。
        expect(wrapper.find('[data-testid="settings-nav-ops-presets"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="settings-nav-ops-audit"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-nav-ops-config-locks"]').exists()).toBe(true);
        state.canManageRoles = true;
        const withRoles = mountSidebar("instance", "");
        expect(withRoles.text()).toContain("授权预设与授权");
        expect(withRoles.find('[data-testid="settings-nav-ops-presets"]').exists()).toBe(true);
    });

    /**
     *  / (A)：**真用** `Sidebar` 组件族，但**不挂第二个 `SidebarProvider`**。
     * 这一条只看「产品有没有退化成手写 DOM / 有没有把 provider 带回来」两件事——
     * 机制级旁路（⌘B、cookie、宽度、tooltip）由 `settings-sidebar-context.spec.ts` 钉。
     * `16rem` 是 `SidebarProvider.vue:84` 的写死宽度，出现即说明有人把 provider 包回来了。
     */
    it("renders the vendored Sidebar family without mounting a SidebarProvider", () => {
        state.capability = true;
        state.canManageRoles = true;
        clearCookies();
        const before = document.cookie;

        const wrapper = mountSidebar("instance", "rag");

        expect(wrapper.find('[data-testid="settings-sidebar"]').exists()).toBe(true);
        expect(wrapper.find('[data-slot="sidebar"]').exists()).toBe(true);
        expect(wrapper.findAll('[data-slot="sidebar-menu"]').length).toBeGreaterThan(0);
        // 每个条目都必须**保住 vendor 标记**：`as-child` + tooltip 会让 TooltipTrigger 的
        // `data-slot` 顶掉 `sidebar-menu-button`（浏览器实测 17 条丢 13 条）⇒ 这里逐条钉住，
        // 将来谁给条目加回 `tooltip` 会立刻红。
        for (const link of wrapper.findAll('[data-testid^="settings-nav-domain-"]')) {
            expect(link.attributes("data-slot")).toBe("sidebar-menu-button");
        }
        // 条目总数同样是派生的。
        expect(wrapper.findAll('[data-slot="sidebar-menu-button"]').length).toBeGreaterThanOrEqual(
            navItemsForLayer("instance").length + 6,
        );
        // 选中态走 vendor 的 `data-active` 语义（`bg-sidebar-accent` / `text-sidebar-accent-foreground`）；
        //  A 案去掉了条目自带的 2px 左竖条（用户看到的「半截括号」）。
        const active = wrapper.find('[data-active="true"]');
        expect(active.exists()).toBe(true);
        expect(active.classes().join(" ")).toContain("bg-sidebar-accent");
        expect(active.classes().join(" ")).toContain("text-sidebar-accent-foreground");
        expect(active.classes().join(" ")).not.toContain("border-l-primary");

        // (A) 的两条外部可观测证据：没有 provider 的 16rem wrapper、没有 cookie 写入
        expect(wrapper.html()).not.toContain("16rem");
        expect(document.cookie).toBe(before);
        expect(document.cookie).not.toContain("sidebar_state");
    });

    /**
     * 首击被吞的根因链是 `SidebarMenuButton as-child` + 内联 `<router-link>` ——
     * reka `Primitive` 的 `Slot` 会 `cloneVNode`，点击处理器与 `to` 落在克隆 vnode 上。
     * 条目必须改为 `:as="RouterLink"`（直接渲染根组件，无克隆层）。
     *
     * 反证：把任一条目改回 `as-child` + 内联 router-link ⇒ 本用例立刻红。
     */
    it("every settings entry renders RouterLink directly (no asChild clone path)", () => {
        state.capability = true;
        state.canManageRoles = true;
        const wrapper = mountSidebar("instance", "rag");
        const buttons = wrapper.findAllComponents(SidebarMenuButton);
        expect(buttons.length).toBeGreaterThan(0);
        for (const button of buttons) {
            expect(
                button.props("asChild"),
                "asChild reintroduces the Slot clone path that swallowed the first click",
            ).toBeFalsy();
            expect(button.props("as"), "entry must render a RouterLink root").toBeTruthy();
            expect(button.attributes("to")).toBeTruthy();
        }
    });

    it("层组次序 = 高 → 低（instance → user → workspace-default）", async () => {
        // 锚在语义 id（settings-nav-*）上，不锚 class/testid 组名：
        // `settings-nav-group-primary` 被实例组与个人组复用，拿它排序会得到错误次序。
        // 顺序真相 = lib/settingsIa.ts#SETTINGS_LAYERS（= SETTINGS_LAYERS_LOW_TO_HIGH 的反序）。
        state.capability = true;
        const wrapper = mountSidebar("instance");
        await flushPromises();
        const ids = wrapper.findAll('[id^="settings-nav-"]').map((el) => el.attributes("id"));
        expect(ids.slice(0, 3)).toEqual([
            "settings-nav-instance",
            "settings-nav-user",
            "settings-nav-workspace-default",
        ]);
        wrapper.unmount();
    });

    it("分组标题 testid：作用域化锚点在同一渲染树里唯一，层无关锚点按层计次", async () => {
        // 判据是**机器计数**，不是注释：左栏曾把同一个常量 testid 挂在 5 处
        // （4 处本组标题 + ResourceNav 被渲染 2 次），任何 getByTestId 都可能命中错的那个。
        // 定性结论：这些标题**语义相同**（层内二级组标签），故作用域化而不是拆成语义名。
        //  修正判据（cp-1 第一版把两类锚点混在一起判唯一，必然假红）：
        //  · 层无关锚点（primary / items / ops-* / group*Resources）每渲染一层就各有一份，跨层重复是设计意图
        //  —— 同一事实在本文件 123 行「primary 期望 2 个」里早已断言；要求它们全局唯一等于逼着把层信息塞进 id，
        //  而分层靠的是 #settings-nav-<layer> 容器。
        //  · 作用域化锚点（domains-* 这类标识"某层里的某个组"的）必须树内唯一。
        state.capability = true;
        state.canManageRoles = true;
        const wrapper = mountSidebar("instance", "rag");
        // 两层都展开：只有跨层同时在场，唯一性判据才真的覆盖到"ResourceNav 被渲染 2 次"这个原始缺陷。
        await wrapper.find("#settings-nav-user").trigger("click");
        await flushPromises();
        expect(wrapper.findAll('[data-testid="settings-nav-group-secondary"]').length).toBe(0);
        const ids = wrapper
            .findAll('[data-testid^="settings-nav-group-"]')
            .map((el) => el.attributes("data-testid") ?? "");
        const LAYER_AGNOSTIC =
            /^settings-nav-group-(primary|items|ops-.*|groupInstanceResources|groupMyResources)$/;
        const scoped = ids.filter((id) => !LAYER_AGNOSTIC.test(id));
        expect(scoped.length).toBeGreaterThan(0);
        // ① 作用域化锚点：树内唯一（原缺陷的机器判据，保留）
        expect(new Set(scoped).size).toBe(scoped.length);
        // ② 层无关锚点：允许重复，但重复次数必须等于渲染出来的层数（2），不是随便重复
        expect(ids.filter((id) => id === "settings-nav-group-primary")).toHaveLength(2);
        wrapper.unmount();
    });

    //  ⑨ 类 H-02（settings-ui-issue-inventory）：滚动交给 vendor `ScrollArea`。
    // 判据锚 vendor 契约 `data-slot="scroll-area"` 而不是 import 路径 —— 换件就会红。
    // 同时钉住 `overflow-y-auto` 不在 nav 上：两层滚动容器（ScrollArea viewport + 原生 overflow）
    // 会让滚动条口径分叉，这正是 H-02 的原始缺陷。
    it("H-02: 左栏滚动是 vendor ScrollArea，nav 不再自带 overflow-y-auto", async () => {
        state.capability = true;
        state.canManageRoles = true;
        const wrapper = mountSidebar("instance", "rag");
        await flushPromises();

        const nav = wrapper.get('[data-testid="settings-sidebar"]');
        // 语义容器不变（e2e/规格锚点仍在 nav 上），只换滚动实现
        expect(nav.element.tagName).toBe("NAV");
        expect(nav.element.closest('[data-slot="scroll-area"]')).not.toBeNull();
        expect(wrapper.find('[data-slot="scroll-area-viewport"]').exists()).toBe(true);
        expect(nav.classes()).not.toContain("overflow-y-auto");
        // flex 容器职责仍在 nav（内距与组间距是它的事），否则组间节奏会跟着件一起变
        expect(nav.classes()).toContain("flex");
        expect(nav.classes()).toContain("min-h-full");
        wrapper.unmount();
    });

    //  ⑨ 类 H-08：`truncate` 只是把长标签切掉，信息本身还在 —— 必须能通过 title 取回。
    // 判据扫**所有**截断标签（层组标题 3 处 + 条目 4 处），不逐个写死：以后新增条目忘了 title 也会红。
    it("H-08: 每个 truncate 的标签都带非空 title（截断后信息可恢复）", async () => {
        state.capability = true;
        state.canManageRoles = true;
        const wrapper = mountSidebar("instance", "rag");
        await flushPromises();
        // 两层同时展开，覆盖 instance / user 两个块；workspace-default 收起态不渲染标签
        await wrapper.find("#settings-nav-user").trigger("click");
        await flushPromises();

        const truncating = wrapper.findAll("span.truncate");
        expect(truncating.length).toBeGreaterThanOrEqual(6);
        const missing = truncating
            .filter((el) => !(el.attributes("title") ?? "").trim())
            .map((el) => el.text());
        expect(missing).toEqual([]);
        // title 就是那段被截断的文字本身（不是重复的层级名/空串）
        const layerTitle = wrapper.get('span[title="实例配置"]');
        expect(layerTitle.text()).toBe("实例配置");
        wrapper.unmount();
    });

    /*
     * 左栏每个菜单列表都要有**互不相同**的可访问名。
     *
     * 修前实测 `aria-labelledby` = 0 ⇒ 读屏只念「列表 N 项」，且三层都叫「域」，不知道该念哪一层。
     * 修法不是写死 `aria-label`（会绕开 i18n），而是 `aria-labelledby` 指向两个**已存在的可见文本**：
     * 层标题（`CollapsibleTrigger` 的 `settings-nav-<layer>`）+ 组标签
     * （`SidebarGroupLabel` 的 `settings-group-label-<layer>-<group>`；前缀刻意避开
     * `settings-nav-`，否则会污染既有「层组次序」用例的 `[id^="settings-nav-"]` 选择器）。
     *
     * 这里不只断属性在不在，而是**把名字解出来**：属性挂着却指向不存在的 id 是这条修法最容易出的假绿
     * （读屏拿到的仍是空名），所以每个 id 都要能在 DOM 里找到、且解出的文字非空。
     */
    it("gives every sidebar menu a distinct accessible name", async () => {
        state.capability = true;
        state.canManageRoles = true;
        const wrapper = mountSidebar("instance", "rag");
        // 三层全部展开，否则少渲染一层会让「互不相同」白给。
        await wrapper.find("#settings-nav-user").trigger("click");
        await flushPromises();
        await wrapper.find("#settings-nav-workspace-default").trigger("click");
        await flushPromises();

        const menus = wrapper.findAll('[data-slot="sidebar-menu"]');
        expect(menus.length).toBeGreaterThanOrEqual(4);

        const names = menus.map((menu) => {
            const ids = (menu.attributes("aria-labelledby") ?? "").split(/\s+/).filter(Boolean);
            expect(ids.length).toBeGreaterThan(0);
            const parts = ids.map((id) => {
                const target = wrapper.find(`#${id}`);
                expect(target.exists(), `aria-labelledby 指向的 #${id} 不在 DOM 里`).toBe(true);
                return target.text().trim();
            });
            const name = parts.filter(Boolean).join(" ");
            expect(name).not.toBe("");
            return name;
        });

        // 主判据：互不相同（三层同名「域」正是修前的原始缺陷）。
        expect(new Set(names).size, `可访问名重复：${names.join(" | ")}`).toBe(names.length);
        // 三层各至少出现一次，否则「互不相同」可能只是少渲染了一层。
        expect(names.some((name) => name.includes("实例配置"))).toBe(true);
        expect(names.some((name) => name.includes("用户配置"))).toBe(true);
        expect(names.some((name) => name.includes("默认配置"))).toBe(true);
        wrapper.unmount();
    });
});

function clearCookies() {
    for (const part of document.cookie.split(";")) {
        const name = part.split("=")[0]?.trim();
        if (name) document.cookie = `${name}=; path=/; max-age=0`;
    }
}
