import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { ref } from "vue";
import SettingsDomainView from "../SettingsDomainView.vue";
import type * as configModule from "../../../stores/config";

/**
 * PLAN-0752 M1 的域页三分支（verify.md「入口分层」）与 V26 拦截：
 *
 * - 矩阵里没有的组合（user + logging）⇒ 404 视图，且**不挂载**面板；
 * - 层存在但无 cap:instance:admin ⇒ 403 视图，且**不发**配置请求（V4）；
 * - 实例独占域给「切到用户层」入口，点击只出提示、不跳转（V26）。
 */
const state = {
    capability: true,
    /** PLAN-0766 T3.3：workspace-default 的写权限门（能力原子，不是角色名）。 */
    atom: true,
    /** task-5（D-1521 M-1）：实例层读面判据 = 动作原子 READ_INSTANCE_CONTENT。 */
    readAtom: true,
    /** task-5（D-1521 M-2）：实例层写面判据 = 动作原子 WRITE_INSTANCE_CONTENT（缺则只读）。 */
    writeAtom: true,
    /** task-5：原子投影的四态（idle/loading/ready/error）；未 ready 时不得判 403。 */
    permissionsStatus: "ready" as "idle" | "loading" | "ready" | "error",
    /** task-112/121：pending 的经济判据是「该层是否已有载荷」，故 layerConfig 必须可变。 */
    layerConfig: ref<Record<string, Record<string, Record<string, string>>>>({
        instance: { logging: { level: "INFO" } },
        user: { rag: { k: "v" } },
    }),
    /** 全局瞬时标志：task-121 起 pending **不得**跟随它（否则面板挂载/卸载循环）。 */
    layerLoading: ref(false),
    loadLayerDomains: vi.fn<(layer: string) => Promise<void>>(() => Promise.resolve()),
    routeQuery: {} as Record<string, string | undefined>,
    replace: vi.fn<(arg: { query: Record<string, unknown> }) => Promise<void>>(() =>
        Promise.resolve(),
    ),
};

// 域页要读 ?tab=（approval-policy 的域内页签，T3.3）⇒ 组件测试需要 router 的两个入口。
// task-190：整页离开守卫经 useDraftLeaveGuard 注册 onBeforeRouteLeave/Update。这里把两者**收下来**，
// 供「接线」用例直接调用守卫函数（真导航语义由 useDraftLeaveGuard.spec.ts 用真 router 覆盖）。
const guardHooks = vi.hoisted(() => ({ leave: [] as Array<() => unknown> }));
vi.mock("vue-router", () => ({
    useRoute: () => ({ query: state.routeQuery }),
    useRouter: () => ({ replace: state.replace }),
    onBeforeRouteLeave: (guard: () => unknown) => {
        guardHooks.leave.push(guard);
    },
    onBeforeRouteUpdate: (guard: () => unknown) => {
        guardHooks.leave.push(guard);
    },
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        get hasInstanceAdminCapability() {
            return state.capability;
        },
        /** M-1：镜像 CP 的 `ConfigController.canReadInstanceContent()`（动作原子）。 */
        get canReadInstanceContent() {
            return state.readAtom;
        },
        get selfPermissionsStatus() {
            return state.permissionsStatus;
        },
        hasInstanceAtom: (actionClass: string) =>
            actionClass === "WRITE_INSTANCE_CONTENT" ? state.writeAtom : state.atom,
        ensureSelfPermissions: () => Promise.resolve(true),
    }),
}));

vi.mock("../../../stores/config", async () => {
    const actual = await vi.importActual<typeof configModule>("../../../stores/config");
    return {
        ...actual,
        useConfigStore: () => ({
            get layerConfig() {
                return state.layerConfig.value;
            },
            loadLayerDomains: state.loadLayerDomains,
            get layerLoading() {
                return state.layerLoading.value;
            },
        }),
    };
});

const messages = {
    "zh-CN": {
        settings: {
            domainLogging: "日志",
            domainRag: "检索增强（RAG）",
            // D-1122 / T2.4：workspace-default 层的承载域改为 agent-config（模型域已退出该层）。
            groupAgentConfig: "智能体配置",
            domainAgentRuntime: "智能体运行时",
            domainAgentRuntimeHint: "控制智能体运行时的轮次/预算",
            domainApprovalPolicy: "审批策略",
            saveFailed: "保存失败",
            builtInTools: "内置工具",
            // task-5（D-1521 M-2=B）：实例层只读信息条用到的两条（标题点名原子，详情给中文名）。
            // task-69：403 卡片也点名原子 ⇒ 读面原子的中文名必须在夹具里（缺了 t() 会回显裸键，
            // 裸键守卫当场红 —— 这条不是顺手补，是本卡的判据之一）。
            permissionAtom: {
                writeInstanceContent: "写入实例内容",
                readInstanceContent: "读取实例内容",
            },
            ia: {
                instanceReadonlyTitle: "只读：缺少 {atom} 权限",
                instanceReadonlyDetail: "写入需要 {atom}（{label}）。",
                domainKeysCount: "本层存有 {count} 个配置值（含只读）",
                domainEditableCount: "可编辑 {count} 项",
                // task-190：整页草稿的离开确认四键（zh 侧真值同形）。
                leaveDraftTitle: "有未保存的改动",
                leaveDraftDesc: "以下配置域有未保存的改动：{domains}。离开这一页会丢弃这些修改。",
                leaveDraftKeep: "继续编辑",
                leaveDraftDiscard: "丢弃并离开",
                switchToUserLayer: "切到用户层",
                layerOnlyInstance: "该域仅在实例层可配置",
                layerOnlyInstanceDetail: "{domain} 不在用户层的可写域清单里",
                dismiss: "知道了",
                approvalTabPolicy: "审批策略",
                navToolFaces: "工具分类",
                builtInToolsSummaryBody:
                    "工具分类统一在资源 > 内置工具维护；本页不再提供编辑入口。",
                builtInToolsSummaryLink: "去资源 > 内置工具",
                // task-69：按**动作原子**口径（能力位口径是假陈述，见用例断言②）。
                forbiddenTitle: "这一层需要「{atom}」权限",
                layerInstance: "实例配置",
                layerWorkspaceDefault: "工作区默认",
                layerUser: "用户配置",
                wsDefaultReadonlyTitle: "只读",
                wsDefaultReadonlyDetail: "缺少 MANAGE_WORKSPACE_DEFAULT_CONFIG",
                fourLayerOrderLabel: "生效顺序",
                fourLayerLowToHigh: "（低 → 高）",
                fourLayerWorkspace: "工作区",
                fourLayerWorkspaceDefault: "工作区默认",
                fourLayerUser: "个人",
                fourLayerInstance: "实例",
                fourLayerDetail: "工作区 → 工作区默认 → 个人 → 实例",
                fourLayerHelp: "生效顺序说明",
                // task-1044：task-1022 在 LayerPrecedenceBadges.vue:81 新增 <details> 折叠键；
                // 本夹具只定义 zh-CN（createI18n 的 locale 也是 zh-CN），值逐字照 src/i18n/messages/settings.ts:173。
                fourLayerDetailToggle: "查看详情",
                // 夹具照产品文案（含 task-18 裁定的「去哪授予」那句）——断言要能复算，就不能只给半句。
                // 夹具照产品文案逐字（含 task-18 裁定的「去哪授予」那句）——断言要能复算，就不能只给半句。
                forbiddenBody:
                    "你的账号缺少「{atom}」权限（{code}），因此不加载配置。这是授权问题，不是功能缺失：可以改用个人层，或请管理员在「设置 → 授权预设与绑定」为你的账号授予该权限。",
                backToUserLayer: "去用户层",
                // task-509（E-03）：取数失败必须有独立文案 + 重试，不许借用 saveFailed。
                domainLoadFailed: "配置加载失败",
                // task-536：加载期要有**可见**文案（骨架不说话）。
                domainLoading: "正在加载配置…",
                notFoundTitle: "这个页面不存在",
                notFoundBody: "该层没有这个配置域",
                backToDefault: "回到默认页",
            },
            errorSurface: { retry: "重试" },
        },
        common: { loading: "加载中…" },
    },
};

function mountView(
    layer: "instance" | "workspace-default" | "user",
    domain: string,
    stubs: { panels?: unknown } = {},
    // task-510：键盘/焦点类判据要求节点真的在 document 里（不在就不会被聚焦），
    // 只有这类用例才 attachTo —— 其余用例保持不挂到 body，避免相互污染。
    options: { attach?: boolean } = {},
) {
    const i18n = createI18n({ legacy: false, locale: "zh-CN", messages });
    return mount(SettingsDomainView, {
        ...(options.attach ? { attachTo: document.body } : {}),
        props: { layer, domain },
        global: {
            plugins: [i18n],
            stubs: {
                ConfigLayerPanels: stubs.panels ?? {
                    name: "ConfigLayerPanels",
                    emits: ["editable-count"],
                    template: '<div data-testid="panels-stub" />',
                },
                ToolFacesView: { template: '<div data-testid="tool-faces-stub" />' },
                RouterLink: {
                    props: { to: { type: [String, Object], required: false, default: "" } },
                    template: "<a :data-to='JSON.stringify(to)'><slot /></a>",
                },
            },
        },
    });
}

describe("SettingsDomainView", () => {
    beforeEach(() => {
        state.capability = true;
        state.atom = true;
        state.readAtom = true;
        state.writeAtom = true;
        state.permissionsStatus = "ready";
        state.routeQuery = {};
        state.layerLoading.value = false;
        state.layerConfig.value = {
            instance: { logging: { level: "INFO" } },
            user: { rag: { k: "v" } },
        };
        state.loadLayerDomains.mockClear();
        state.loadLayerDomains.mockImplementation(() => Promise.resolve());
        state.replace.mockClear();
    });

    // ---- task-1686：工具分类归位到资源区，审批策略只留只读摘要 + 链接 ----
    it("keeps only a read-only pointer on approval-policy and no editable tool table", async () => {
        const wrapper = mountView("instance", "approval-policy");
        await flushPromises();

        expect(wrapper.find('[data-testid="settings-domain-tabs"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="tool-faces-stub"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="tool-faces-view"]').exists()).toBe(false);

        const summary = wrapper.get('[data-testid="settings-builtin-tools-summary"]');
        expect(summary.text()).toContain("内置工具");
        expect(summary.text()).toContain("本页不再提供编辑入口");
        expect(wrapper.find('[data-testid="panels-stub"]').exists()).toBe(true);
    });

    it("links the approval-policy summary to the resource tool page and only there", async () => {
        const approval = mountView("instance", "approval-policy");
        await flushPromises();
        const link = approval.get('[data-testid="settings-builtin-tools-link"]');
        expect(link.attributes("data-to")).toContain("resources-tool-descriptors");

        const plain = mountView("instance", "rag");
        await flushPromises();
        expect(plain.find('[data-testid="settings-builtin-tools-summary"]').exists()).toBe(false);
    });

    it("renders the domain panel for a valid combination", async () => {
        const wrapper = mountView("user", "rag");
        await flushPromises();
        expect(wrapper.find('[data-testid="settings-domain-view"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-domain-title"]').text()).toBe(
            "检索增强（RAG）",
        );
        expect(wrapper.find('[data-testid="panels-stub"]').exists()).toBe(true);
        expect(state.loadLayerDomains).toHaveBeenCalledWith("user");
    });

    it("renders 404 for a combination the matrix does not have (user + logging)", async () => {
        const wrapper = mountView("user", "logging");
        await flushPromises();
        expect(wrapper.find('[data-testid="settings-not-found"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="panels-stub"]').exists()).toBe(false);
        expect(state.loadLayerDomains).not.toHaveBeenCalled();
    });

    // task-5（D-1521 M-1=B）：实例层读面判据换成 CP 的动作原子 READ_INSTANCE_CONTENT。
    // task-69：**判据对了、文案却在说另一件事** —— 原文案按能力位口径（「你的账号没有「实例管理员」
    // 能力」），而判据是动作原子，两者互不蕴含（`SettingsDomainView.vue:77-86` 的①②）。于是本用例
    // 的场景（持能力位、缺原子 = 反面②）里，页面拒绝得对、理由却说错了：账号明明有那个能力位。
    // ⇒ 增加的两条断言钉住「文案说的是**缺哪个原子**」，并钉住「**不再**声称缺能力位」。
    it("renders 403 and loads nothing without READ_INSTANCE_CONTENT (V4 / M-1)", async () => {
        state.readAtom = false;
        state.capability = false;
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        expect(wrapper.find('[data-testid="settings-forbidden"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="panels-stub"]').exists()).toBe(false);
        expect(state.loadLayerDomains).not.toHaveBeenCalled();

        // ① 文案点名缺的**原子**：中文名（permissionAtomLabels 词表）+ 机器码都在屏上。
        //    机器码是锚——中文名可被改词，机器码必须与 CP 的 `canReadInstanceContent()` 逐字一致。
        const copy = wrapper.get('[data-testid="settings-forbidden"]').text();
        expect(copy).toContain("READ_INSTANCE_CONTENT");
        expect(copy).toContain("读取实例内容");
        // ② 文案**不再**声称账号缺「实例管理员」能力（本用例里账号到底有没有能力位不算判据；
        //    判据是这句话表述的是**能力位**，而拒绝的原因是**动作原子**）。
        expect(copy).not.toContain("实例管理员");
        // ③ 保留「下一步去哪授予」（task-18 裁定）：只说"请管理员授予"用户拿不到动作。
        expect(copy).toContain("授权预设与绑定");
    });

    /**
     * task-69 的**反面格**：持能力位、缺原子（D-1521 M-1 的反面②）。
     *
     * <p>这条用例存在的理由是把两个变量拆开：修前 `capability=false` 与 `readAtom=false` 一起置假，
     * 于是「文案说能力位」和「文案说原子」在读数上都自洽 —— 缺陷在那种夹具下**不可观测**。
     * 真实事故里账号 `isInstanceAdmin: true`（Lead 实拍 `/auth/me`），缺的只是原子。</p>
     */
    it("403 文案按原子口径，即便账号持有实例管理员能力位（反面②）", async () => {
        state.readAtom = false;
        state.capability = true;
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        expect(wrapper.find('[data-testid="settings-forbidden"]').exists()).toBe(true);
        const copy = wrapper.get('[data-testid="settings-forbidden"]').text();
        expect(copy).toContain("READ_INSTANCE_CONTENT");
        // 假陈述判据：不能把判据(原子)说成能力位。
        expect(copy).not.toContain("实例管理员");
        expect(state.loadLayerDomains).not.toHaveBeenCalled();
    });

    it("lets an atom-only account read the instance layer (CP serves it, UI must not block)", async () => {
        // 反向：有原子、无 cap:instance:admin（定制角色）。旧判据在这里会误挡（比 CP 窄）。
        state.readAtom = true;
        state.capability = false;
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        expect(wrapper.find('[data-testid="settings-forbidden"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="settings-domain-view"]').exists()).toBe(true);
        expect(state.loadLayerDomains).toHaveBeenCalledWith("instance");
    });

    it("does not decide 403 while the atom projection is still loading (三态)", async () => {
        // 投影未 ready ⇒ 既不 403 也不放行（不发请求）；等 ready 后才判。
        state.readAtom = false;
        state.capability = false;
        state.permissionsStatus = "loading";
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        expect(wrapper.find('[data-testid="settings-forbidden"]').exists()).toBe(false);
        expect(state.loadLayerDomains).not.toHaveBeenCalled();
    });

    it("WUI-009：投影未落定但层数据未回时也先给首帧骨架，不留空白内容区", async () => {
        state.readAtom = false;
        state.capability = false;
        state.permissionsStatus = "loading";
        state.layerConfig.value = { instance: {}, user: {} };
        state.loadLayerDomains.mockImplementation(() => new Promise(() => {}));
        const wrapper = mountView("instance", "model-config");
        await flushPromises();

        expect(wrapper.find('[data-testid="settings-forbidden"]').exists()).toBe(false);
        const loading = wrapper.get('[data-testid="settings-domain-loading"]');
        expect(loading.attributes("aria-busy")).toBe("true");
        expect(loading.findAll('[data-slot="skeleton"]').length).toBeGreaterThan(1);
        expect(loading.text().trim().length).toBeGreaterThan(0);
    });

    it("renders the instance layer read-only (not 403) when WRITE_INSTANCE_CONTENT is missing", async () => {
        // M-2=B：能读就让他读，写面降级成只读 + 点名缺的原子。
        state.readAtom = true;
        state.writeAtom = false;
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        expect(wrapper.find('[data-testid="settings-forbidden"]').exists()).toBe(false);
        const notice = wrapper.get('[data-testid="settings-instance-readonly-notice"]');
        expect(notice.text()).toContain("WRITE_INSTANCE_CONTENT");
        expect(wrapper.find('[data-testid="panels-stub"]').attributes("readonly")).toBeDefined();
        expect(state.loadLayerDomains).toHaveBeenCalledWith("instance");
    });

    it("keeps the instance layer editable when the write atom is present", async () => {
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        expect(wrapper.find('[data-testid="settings-instance-readonly-notice"]').exists()).toBe(
            false,
        );
        expect(wrapper.find('[data-testid="panels-stub"]').attributes("readonly")).toBeUndefined();
    });

    it("blocks the cross-layer switch instead of navigating (V26)", async () => {
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        const button = wrapper.find('[data-testid="settings-switch-layer"]');
        expect(button.exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-layer-block-notice"]').exists()).toBe(false);
        await button.trigger("click");
        const notice = wrapper.find('[data-testid="settings-layer-block-notice"]');
        expect(notice.exists()).toBe(true);
        expect(notice.text()).toContain("该域仅在实例层可配置");
    });

    /**
     * H-05（task-227 ⑨ 类）：这枚按钮原先是手搓 `<button class="rounded px-1 text-xs …">`。
     * 换 vendor `Button` 只解决「焦点环与禁用/按压反馈各写一遍」，**不许顺带升级视觉权重** ——
     * 它是低频逃生入口，用 `link` 变体的 primary 蓝会把注意力预算从主 CTA 上抢走（DEV-011 §10）。
     */
    it("H-05: 「改去个人层」是 ghost Button，视觉权重保持中性", async () => {
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        const button = wrapper.get('[data-testid="settings-switch-layer"]');
        expect(button.attributes("data-slot")).toBe("button");
        expect(button.attributes("data-variant")).toBe("ghost");
        expect(button.classes()).toContain("text-muted-foreground");
        expect(button.classes()).toContain("hover:underline");
        // task-10 / batch-3（触控）：`size="xs"` + `h-auto` 只有 text-xs 行盒（≈18.6px），
        // 低于 SC 2.5.8 的 24×24 ⇒ 补 `min-h-7`（4px × 7 = 28px；3.5px 栅格时代是 24.5px）。
        // 档位仍是 xs，视觉重量不动。
        expect(button.classes()).toContain("min-h-7");
        // 点下去仍是「说明为什么不能切」，不是导航
        await button.trigger("click");
        expect(wrapper.find('[data-testid="settings-layer-block-notice"]').exists()).toBe(true);
    });

    /**
     * task-39（源 task-227 ⑨ 类 H-04 残余 + H-05 残余）：提示条容器与关闭键此前是手搓的
     * （自写 `rounded-md border bg-muted/40` 容器 + 裸 `<button>` 关闭键）。
     * 判据看 `data-slot` 而不是 class —— 形状能用 class 仿，组件身份仿不出来
     * （同 `:305` 的 H-05 用例口径）。
     */
    it("task-39: 层阻断提示条是 vendor Alert，关闭键是 ghost Button 且能关掉", async () => {
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        await wrapper.get('[data-testid="settings-switch-layer"]').trigger("click");

        const notice = wrapper.get('[data-testid="settings-layer-block-notice"]');
        expect(notice.attributes("data-slot")).toBe("alert");
        // 非阻断信息条：不能是 vendor 默认的 role="alert"（那会在每次进页时抢占播报）
        expect(notice.attributes("role")).toBe("status");
        expect(notice.text()).toContain("该域仅在实例层可配置");

        const dismiss = notice.get('[data-testid="settings-layer-block-dismiss"]');
        expect(dismiss.attributes("data-slot")).toBe("button");
        expect(dismiss.attributes("data-variant")).toBe("ghost");
        // 同上：提示条里的关闭键也是 xs 档，命中盒靠 min-h-7 顶到 28px（4px × 7）才达标。
        expect(dismiss.classes()).toContain("min-h-7");
        await dismiss.trigger("click");
        expect(wrapper.find('[data-testid="settings-layer-block-notice"]').exists()).toBe(false);
    });

    it("offers no cross-layer switch for a domain the user layer can write", async () => {
        const wrapper = mountView("instance", "rag");
        await flushPromises();
        expect(wrapper.find('[data-testid="settings-switch-layer"]').exists()).toBe(false);
    });
});

/**
 * task-112 / task-121：pending（还没回来）**不是**空（本域 0 项），但判据必须**单调**：
 * 首次加载期间显示 loading 面；该层一旦落定，**后续 reload 不得退回卸载态** —— 否则
 * `ProviderHub.load()`（旧 `:763`）在 mount 时也调 `loadLayerDomains` ⇒「面板挂载 → 全局
 * `layerLoading` 置真 → pending 真 → 面板卸载 → 取数结束 → 重挂」自持循环（dev-3 实测 63 轮/秒、
 * 5.357 s 内 672 次 `/provider-catalog`）。四条用例：
 * ① 首次待载 ⇒ loading 面、无「0 项配置」、无面板；
 * ② 落定 ⇒ summary + 面板；
 * ③ 落定后再发生 reload（全局 `layerLoading` 翻转）⇒ 面板**保持挂载**、loading 面**不出现**（循环回归）；
 * ④ 面板桩在 mount 时回写 `loadLayerDomains`（复刻旧 ProviderHub 行为）⇒ 挂载次数与取数次数有界。
 */
describe("SettingsDomainView pending state (task-112/121)", () => {
    beforeEach(() => {
        state.capability = true;
        state.atom = true;
        state.readAtom = true;
        state.writeAtom = true;
        state.permissionsStatus = "ready";
        state.routeQuery = {};
        state.layerLoading.value = false;
        state.layerConfig.value = { instance: {}, user: {} };
        state.loadLayerDomains.mockClear();
        state.loadLayerDomains.mockImplementation(() => Promise.resolve());
    });

    it("shows the loading surface instead of 「0 项配置」 before the layer has any payload", async () => {
        state.layerLoading.value = true;
        const wrapper = mountView("instance", "logging");
        await flushPromises();

        expect(wrapper.find('[data-testid="settings-domain-loading"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-domain-summary"]').exists()).toBe(false);
        // task-121：面板**不卸载**（v-show 隐藏），只在视觉上让位给加载面 —— 卸载会诱发 mount 循环。
        expect(wrapper.find('[data-testid="panels-stub"]').exists()).toBe(true);
        expect(
            wrapper.get('[data-testid="settings-domain-panels"]').attributes("style") ?? "",
        ).toContain("display: none");
        expect(wrapper.text()).not.toContain("本层存有 0 个配置值");
    });

    it("renders the summary and the panel once the layer resolves", async () => {
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        expect(wrapper.find('[data-testid="settings-domain-loading"]').exists()).toBe(true);

        state.layerConfig.value = { instance: { logging: { level: "INFO" } }, user: {} };
        await flushPromises();

        expect(wrapper.find('[data-testid="settings-domain-loading"]').exists()).toBe(false);
        const summary = wrapper.find('[data-testid="settings-domain-summary"]').text();
        expect(summary).toContain("本层存有 1 个配置值（含只读）");
        // task-18（源 = task-6 候选 C-2）：主文案不得回退成数据模型词「配置键」。
        expect(summary).not.toContain("配置键");
        expect(wrapper.find('[data-testid="panels-stub"]').isVisible()).toBe(true);
    });

    // 循环回归：旧实现 `pending = layerLoading` 会让这里重新出现 loading 面并卸载面板。
    it("承接面板上报的可编辑字段数（M>0 只出标题右侧徽标，主文案是键数）", async () => {
        state.layerConfig.value = {
            instance: { logging: { level: "INFO", levelAgent: "INFO" } },
            user: {},
        };
        const wrapper = mountView("instance", "logging");
        await flushPromises();

        // 默认桩不上报 ⇒ 只显示主文案（键数 2），徽标不出现。
        expect(wrapper.find('[data-testid="settings-domain-summary"]').text()).toContain(
            "本层存有 2 个配置值（含只读）",
        );
        expect(wrapper.find('[data-testid="settings-domain-editable-count"]').exists()).toBe(false);

        // 面板上报 2 个可编辑字段 ⇒ 标题右侧徽标出现（task-78：整句降级为极小数徽标）。
        wrapper.findComponent({ name: "ConfigLayerPanels" }).vm.$emit("editable-count", 2);
        await wrapper.vm.$nextTick();
        const editable = wrapper.find('[data-testid="settings-domain-editable-count"]');
        expect(editable.exists()).toBe(true);
        expect(editable.text()).toBe("可编辑 2 项");
        // 量纲判据（task-78）：不再是整句，也不再和「键数」混成一句话。
        expect(editable.text()).not.toContain("当前页");
        // 位置判据：徽标紧跟在域标题之后（标题右侧），不在右侧工具组里。
        expect(
            wrapper.find('[data-testid="settings-domain-title"]').element.nextElementSibling,
        ).toBe(editable.element);
        wrapper.unmount();
    });

    it("keeps the panel tree mounted when a reload flips the global loading flag", async () => {
        state.layerConfig.value = { instance: { logging: { level: "INFO" } }, user: {} };
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        expect(wrapper.find('[data-testid="panels-stub"]').exists()).toBe(true);

        state.layerLoading.value = true;
        await flushPromises();

        expect(wrapper.find('[data-testid="settings-domain-loading"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="panels-stub"]').isVisible()).toBe(true);
        expect(wrapper.find('[data-testid="settings-domain-summary"]').text()).toContain(
            "本层存有 1 个配置值（含只读）",
        );
    });
    // 循环回归（dev-3 trace）：子组件在挂载/重载时回写全局 `layerLoading`。判据是**面板子树不被重建** ——
    // 卸载/重挂正是「挂载 ⇒ 取数 ⇒ pending ⇒ 卸载 ⇒ 重挂」自持循环的载体。
    it("keeps the same panel subtree identity across reloads (no unmount ⇒ no re-mount loop)", async () => {
        state.layerConfig.value = { instance: { logging: { level: "INFO" } }, user: {} };
        const wrapper = mountView("instance", "logging");
        await flushPromises();

        const stub = wrapper.find('[data-testid="panels-stub"]');
        expect(stub.exists()).toBe(true);
        expect(stub.isVisible()).toBe(true);
        const node = stub.element;

        // 复刻 6 次「子组件回写 `layerLoading`」的 reload：面板必须原地不动（同一 DOM 节点）。
        for (let round = 0; round < 6; round++) {
            state.layerLoading.value = true;
            await flushPromises();
            expect(wrapper.find('[data-testid="settings-domain-loading"]').exists()).toBe(false);
            state.layerLoading.value = false;
            await flushPromises();
        }

        expect(wrapper.find('[data-testid="panels-stub"]').element).toBe(node);
        // 页面自身只取一次数；子组件不得因重挂而重复取数。
        expect(state.loadLayerDomains).toHaveBeenCalledTimes(1);
    });
});

// ---- PLAN-0766（task-160）：共享 workspace-default 层的页面行为 ----
describe("SettingsDomainView workspace-default layer", () => {
    beforeEach(() => {
        state.capability = true;
        state.atom = true;
        state.routeQuery = {};
        state.layerLoading.value = false;
        state.layerConfig.value = {
            instance: { rag: { chunkSize: "512" } },
            "workspace-default": { "agent-config": { instructions: "x" } },
            user: {},
        };
        state.loadLayerDomains.mockClear();
        state.loadLayerDomains.mockImplementation(() => Promise.resolve());
    });

    it("renders the workspace-default domain page with four-layer precedence badges", async () => {
        // D-1122 / T2.4：rag 已退出该层（矩阵里没有 ⇒ 路由不注册）⇒ 这里改用仍在矩阵里的
        // agent-config 作为承载页；「rag 在该层 404」由 settingsIa.spec 的 route 断言负责。
        const wrapper = mountView("workspace-default", "agent-config");
        await flushPromises();
        expect(wrapper.find('[data-testid="settings-domain-view"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-domain-title"]').text()).toContain(
            "智能体配置",
        );
        const badges = wrapper.findAll('[data-testid^="layer-badge-"]');
        expect(badges.map((badge) => badge.text())).toEqual([
            "工作区",
            "工作区默认",
            "个人",
            "实例",
        ]);
        expect(
            wrapper.get('[data-testid="layer-badge-workspace-default"]').attributes("data-active"),
        ).toBe("true");
        // task-31：只读信息条已改名，不再复用小写的 no-atom 锚点（两者语义相反）。
        expect(wrapper.find('[data-testid="settings-ws-default-readonly-notice"]').exists()).toBe(
            false,
        );
        // 旧 id 属 `SettingsPermissionGate` 的「本页没有权限原子」语义，本视图任何时候都不该出现。
        expect(wrapper.find('[data-testid="settings-no-atom-notice"]').exists()).toBe(false);
        expect(state.loadLayerDomains).toHaveBeenCalledWith("workspace-default");
    });

    it("fails open to read-only (not 403) when the atom is missing", async () => {
        state.atom = false;
        const wrapper = mountView("workspace-default", "agent-config");
        await flushPromises();
        // 页面照常取数（CP 允许任何已认证用户读该层），只是控件只读 + 信息条说明。
        expect(wrapper.find('[data-testid="settings-domain-view"]').exists()).toBe(true);
        const notice = wrapper.get('[data-testid="settings-ws-default-readonly-notice"]');
        expect(notice.text()).toContain("MANAGE_WORKSPACE_DEFAULT_CONFIG");
        // 语义相反（原子存在、只是未持有）⇒ 不得命中 Gate 的 no-atom 锚点。
        expect(wrapper.find('[data-testid="settings-no-atom-notice"]').exists()).toBe(false);
        // 无 prop 声明的 stub 把 attrs 透传到根元素；布尔属性存在即为 ""（不是 "true"）。
        expect(wrapper.find('[data-testid="panels-stub"]').attributes("readonly")).toBeDefined();
        expect(state.loadLayerDomains).toHaveBeenCalledWith("workspace-default");
    });
});

/**
 * task-509（E-03）：**取数失败 ≠ 保存失败**。
 *
 * <p>修前这一处复用 `settings.saveFailed`（「保存失败，请重试」）：用户打开页面、读配置失败，
 * 屏幕上说的是「保存失败」 ⇒ 用户会以为**自己的修改丢了**，于是重复保存、或报「数据被覆盖」，
 * 而实际连一个 PUT 都没发生。两种失败指向**不同的用户动作**（重试读取 / 检查我的编辑），
 * 文案不许互相借用 —— 这是判据本身，不是措辞偏好。</p>
 */
describe("SettingsDomainView 取数失败态（task-509 E-03）", () => {
    beforeEach(() => {
        state.capability = true;
        state.atom = true;
        state.readAtom = true;
        state.writeAtom = true;
        state.permissionsStatus = "ready";
        state.routeQuery = {};
        state.layerConfig.value = {};
        state.layerLoading.value = false;
        state.replace.mockClear();
    });

    it("给「加载失败」文案 + 可点重试，而不是「保存失败」", async () => {
        state.loadLayerDomains.mockImplementation(() => Promise.reject(new Error("500")));
        const wrapper = mountView("instance", "rag");
        await flushPromises();

        // 反向判据：不得出现"保存失败"——它把读取失败误报成用户的编辑没保存。
        expect(wrapper.text()).not.toContain("保存失败");
        // 正向判据：说清是读取失败。
        expect(wrapper.text()).toContain("加载失败");

        const retry = wrapper.find('[data-testid="settings-domain-load-retry"]');
        expect(retry.exists()).toBe(true);
        expect(retry.text()).toContain("重试");
    });

    it("点重试会重新发起取数（不是装饰按钮）", async () => {
        state.loadLayerDomains.mockImplementation(() => Promise.reject(new Error("500")));
        const wrapper = mountView("instance", "rag");
        await flushPromises();

        state.loadLayerDomains.mockClear();
        state.loadLayerDomains.mockImplementation(() => Promise.resolve());
        await wrapper.get('[data-testid="settings-domain-load-retry"]').trigger("click");
        await flushPromises();

        expect(state.loadLayerDomains).toHaveBeenCalledWith("instance");
        // 成功后失败态消失（重试不是只有一次机会）。
        expect(wrapper.find('[data-testid="settings-domain-load-retry"]').exists()).toBe(false);
    });

    it("WUI-009：失败态只留错误与重试，不展示未加载的空面板", async () => {
        state.loadLayerDomains.mockImplementation(() => Promise.reject(new Error("500")));
        const wrapper = mountView("instance", "rag");
        await flushPromises();

        expect(wrapper.find('[data-testid="settings-domain-load-failed"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-domain-load-retry"]').exists()).toBe(true);
        expect(
            wrapper.get('[data-testid="settings-domain-panels"]').attributes("style") ?? "",
        ).toContain("display: none");
    });
});

/**
 * task-510（H-06/C-05 加载态 + H-03 页签键盘）：这两处都**不许手搓** —— 判据钉的是行为，
 * 不钉 `import`：将来换成别的原语，只要行为还在，这两条仍应通过。
 *
 * <p>修前读数（未改工作树上跑）：① loading 面只有一行 11px 灰字，[`data-slot="skeleton"`]
 * 一个都没有；② 页签是手搓 `<button role="tab">` 列表，**没有 roving focus** ⇒ ArrowRight
 * 无反应（焦点与 `aria-selected` 都不动），键盘用户只能在第一个页签上停住。</p>
 */
describe("SettingsDomainView 加载态与页签键盘（task-510）", () => {
    beforeEach(() => {
        state.capability = true;
        state.atom = true;
        state.readAtom = true;
        state.writeAtom = true;
        state.permissionsStatus = "ready";
        state.routeQuery = {};
        state.layerLoading.value = false;
        state.layerConfig.value = { instance: {}, user: {} };
        state.loadLayerDomains.mockClear();
        state.loadLayerDomains.mockImplementation(() => Promise.resolve());
        state.replace.mockClear();
    });

    it("pending 时渲染 Skeleton（不是一行 11px 灰字）", async () => {
        state.layerLoading.value = true;
        const wrapper = mountView("instance", "logging");
        await flushPromises();

        const loading = wrapper.get('[data-testid="settings-domain-loading"]');
        const skeletons = loading.findAll('[data-slot="skeleton"]');
        // 单行骨架 = 「还是那行字换了个样子」，所以要有块状骨架（≥2）
        expect(skeletons.length).toBeGreaterThan(1);
        // 无障碍：加载态仍要有可读文本，不能只剩会动的方块
        expect(loading.text()).toContain("正在加载配置");
        // task-536：这段文案必须是**可见**的（修前是 sr-only —— 读屏能听见、屏幕上只有灰块）。
        // 判据落在「有不带 sr-only 的文本节点」，不是「text() 里有这几个字」：后者 sr-only 也满足。
        const visibleCopy = loading
            .findAll("p, span")
            .filter((node) => !(node.classes() ?? []).includes("sr-only"));
        expect(
            visibleCopy.map((node) => node.text()).join(""),
            "加载态必须有可见文案（带 aria-busy 或一句话），写给屏幕前的人看",
        ).toContain("正在加载配置");
        // 机械可读：容器要声明自己在忙（读屏与自动化都认这个）
        expect(loading.attributes("aria-busy")).toBe("true");
    });
});

/**
 * task-190 J1：视图层的**接线**判据 —— 面板广播的 dirty 是否真的喂进守卫、确认框是否真的绑在
 * 守卫的挂起决策上。真导航语义由 `useDraftLeaveGuard.spec.ts`（真 memory router）覆盖，这里只证明
 * 「SettingsDomainView 把三者接对了」：dirty-change ⇒ draftLabels、守卫返回挂起 Promise ⇒ 弹窗、
 * 点「丢弃」⇒ 该 Promise 解析为放行。少接一根线，用户就会在无提示的情况下丢草稿。
 */
describe("SettingsDomainView · 整页草稿离开确认（task-190）", () => {
    beforeEach(() => {
        guardHooks.leave.length = 0;
    });

    function panelsStub(wrapper: ReturnType<typeof mountView>) {
        return wrapper.getComponent({ name: "ConfigLayerPanels" });
    }

    it("无草稿：守卫立即放行，不弹确认框", async () => {
        const wrapper = mountView("instance", "logging");
        await flushPromises();
        expect(guardHooks.leave.length, "leave 与 update 两条守卫都要注册").toBe(2);
        await expect(guardHooks.leave[0]() as Promise<boolean>).resolves.toBe(true);
        expect(document.body.querySelector('[data-testid="settings-leave-confirm"]')).toBeNull();
        wrapper.unmount();
    });

    it("有草稿：守卫挂起并弹确认框（点名域），「丢弃并离开」放行且无保存动作", async () => {
        const wrapper = mountView("instance", "logging", {}, { attach: true });
        await flushPromises();
        panelsStub(wrapper).vm.$emit("dirty-change", { count: 1, labels: ["日志"] });
        await flushPromises();

        const decision = guardHooks.leave[0]() as Promise<boolean>;
        await flushPromises();
        const dialog = document.body.querySelector('[data-testid="settings-leave-confirm"]');
        expect(dialog, "有草稿时必须真的把确认框挂出来").not.toBeNull();
        expect(dialog?.textContent).toContain("有未保存的改动");
        expect(dialog?.textContent, "确认框要点名是哪个域").toContain("日志");

        const loadsBefore = state.loadLayerDomains.mock.calls.length;
        const discard = document.body.querySelector<HTMLElement>(
            '[data-testid="settings-leave-discard"]',
        );
        expect(discard).not.toBeNull();
        discard?.click();
        await flushPromises();
        await expect(decision, "丢弃 = 放行导航").resolves.toBe(true);
        expect(document.body.querySelector('[data-testid="settings-leave-confirm"]')).toBeNull();
        // 「丢弃」不许顺手走保存+重取：那会让「丢弃」实际把改动存下来再离开。判据取「配置读面调用次数没变」
        // —— 保存成功后必然 reloadLayer()（再走一次 loadLayerDomains），一次没变说明这条路上没有保存。
        expect(state.loadLayerDomains.mock.calls.length).toBe(loadsBefore);
        wrapper.unmount();
        document.body.innerHTML = "";
    });

    it("有草稿：「继续编辑」取消这次导航，确认框关闭", async () => {
        const wrapper = mountView("instance", "logging", {}, { attach: true });
        await flushPromises();
        panelsStub(wrapper).vm.$emit("dirty-change", { count: 1, labels: ["日志"] });
        await flushPromises();

        const decision = guardHooks.leave[1]() as Promise<boolean>;
        await flushPromises();
        const keep = document.body.querySelector<HTMLElement>(
            '[data-testid="settings-leave-keep"]',
        );
        expect(keep).not.toBeNull();
        keep?.click();
        await flushPromises();
        await expect(decision, "继续编辑 = 取消导航").resolves.toBe(false);
        expect(document.body.querySelector('[data-testid="settings-leave-confirm"]')).toBeNull();
        wrapper.unmount();
        document.body.innerHTML = "";
    });
});
