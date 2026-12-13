import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import type { RouteLocationNormalizedLoaded } from "vue-router";
import { i18n } from "../../../i18n";
import { makeWorkspace } from "../../../tests/setup";

const routeState = vi.hoisted(() => ({
    workspaceId: "66666666-6666-4666-8666-666666666666",
    domain: "" as string,
    query: {} as Record<string, string>,
}));

/** 工作区角色（权限门用例要切 VIEWER；默认 OWNER = 可写）。 */
const roleState = vi.hoisted(() => ({ workspaceRole: "OWNER" as "OWNER" | "EDITOR" | "VIEWER" }));

const routerSpies = vi.hoisted(() => ({
    push: vi.fn<(location: unknown) => Promise<void>>(),
    replace: vi.fn<(location: unknown) => Promise<void>>(),
}));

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
            name: "workspace-settings",
            path: `/workbench/${routeState.workspaceId}/settings`,
            params: { workspaceId: routeState.workspaceId, domain: routeState.domain },
            query: routeState.query,
            hash: "",
            fullPath: `/workbench/${routeState.workspaceId}/settings`,
            matched: [],
            redirectedFrom: undefined,
            meta: {},
        }) as RouteLocationNormalizedLoaded,
    useRouter: () => routerSpies,
}));

/**
 * 提示条里的「去资源区」链接要能被断言到**目标地址**，所以本地注册的 RouterLink stub
 * 把 `to` 暴露成 `data-to`（默认 `<a><slot /></a>` 会吞掉目标，只能断言文案 ——
 * 那种断言看着绿但什么都没验）。
 */
const RouterLinkStub = {
    props: ["to"],
    template: '<a :data-to="String(to)"><slot /></a>',
};

/**
 * MCP / 技能面板：用替身挂在这里，断言「页签真的把面板挂出来了」+
 * 「只读门 prop 真的传下去了」。替身形状按 packages/ui/AGENTS.md 的 async 替身约定写成
 * 组件对象（本 spec 直接同步 vi.mock，不涉及 defineAsyncComponent）。
 * 承重：**删掉 WorkspaceSettingsView 里的 `:readonly="!auth.canWriteWorkspace"` ⇒ 必红**。
 */
vi.mock("../components/WorkspaceMcpPanel.vue", () => ({
    default: {
        name: "WorkspaceMcpPanel",
        props: ["workspaceId", "readonly"],
        template:
            "<div data-testid='stub-mcp-panel' :data-ws='workspaceId' :data-readonly='String(readonly)' />",
    },
}));
vi.mock("../../../components/resources/WorkspaceSkillsPanel.vue", () => ({
    default: {
        name: "WorkspaceSkillsPanel",
        props: ["workspaceId"],
        template: "<div data-testid='stub-skills-panel' :data-ws='workspaceId' />",
    },
}));
vi.mock("../components/WorkspaceGovernanceLogPanel.vue", () => ({
    default: {
        name: "WorkspaceGovernanceLogPanel",
        props: ["workspaceId"],
        template: "<div data-testid='stub-governance-log-panel' :data-ws='workspaceId' />",
    },
}));

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message?: unknown) => string | number>(),
        error: vi.fn<(message?: unknown) => string | number>(),
        warning: vi.fn<(message?: unknown) => string | number>(),
        info: vi.fn<(message?: unknown) => string | number>(),
    },
}));

const WORKSPACE_ID = "66666666-6666-4666-8666-666666666666";
const workspaceNameState = { name: "Workspace" };

/**
 * WorkspaceSettingsView 承载 workspace 层常规信息与可用的页签。
 * `mcp` / `credentials` / `knowledge` 的资源面在资源区（`/resources/<id>?layer=WORKSPACE`）；
 * 迁移提示条不存在 ⇒ `?tab=credentials|knowledge` 只是静默回落「常规」。
 * 本 spec 守住「tab 集合与角色门」「旧链接不 404 也不给指路卡」「members 深链仍重定向」三件事。
 * fetch 对 config 域返回 layer envelope；工作区上下文由 selectWorkspace
 * 的缓存短路提供（fixture 带 name），不额外请求 /workspaces/{id}。
 */
function mockConfigFetch() {
    vi.spyOn(globalThis, "fetch").mockImplementation((input) => mockConfigFetchResponse(input));
}

function mockConfigFetchResponse(input: RequestInfo | URL): Promise<Response> {
    const url = typeof input === "string" ? input : input instanceof URL ? input.href : input.url,
        parsed = new URL(url, "http://localhost");
    if (parsed.pathname.includes("/api/v1/workspaces/")) {
        if ((input as Request).method === "DELETE") {
            return Promise.resolve(new Response(null, { status: 204 }));
        }
        return Promise.resolve(
            new Response(
                JSON.stringify(
                    makeWorkspace({
                        id: WORKSPACE_ID,
                        name: workspaceNameState.name,
                        workspaceRole: roleState.workspaceRole,
                        ownerId: "u1",
                        hostPath: String.raw`C:\Users\u1\AppData\Local\Xihe\workspaces\default`,
                    }),
                ),
                { status: 200 },
            ),
        );
    }
    const layer = parsed.searchParams.get("layer");
    if (!layer) {
        return Promise.resolve(new Response(JSON.stringify({}), { status: 200 }));
    }
    const domain = parsed.pathname.split("/").pop() ?? "",
        entries = domain === "job-policy" ? { defaultTimeoutSecs: "3600" } : {};
    return Promise.resolve(
        new Response(JSON.stringify({ domain, entries, envOverridden: {} }), { status: 200 }),
    );
}

async function mountView(options: { attachTo?: boolean } = {}) {
    const { default: WorkspaceSettingsView } = await import("../pages/WorkspaceSettingsView.vue"),
        wrapper = mount(WorkspaceSettingsView, {
            ...(options.attachTo ? { attachTo: document.body } : {}),
            global: {
                plugins: [i18n],
                stubs: { ProviderHub: true },
                components: { RouterLink: RouterLinkStub },
            },
        });
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
    vi.clearAllMocks();
    routeState.workspaceId = WORKSPACE_ID;
    routeState.domain = "";
    routeState.query = {};
    roleState.workspaceRole = "OWNER";
    workspaceNameState.name = "Workspace";
    localStorage.setItem("xihe-token", "test-token");
    // the wire no longer carries `role`; this spec covers the workspace settings
    // tabs, which are gated by the workspace role/ownership, not by instance capabilities.
    localStorage.setItem("xihe-user", JSON.stringify({ id: "u1", email: "owner@xihe.local" }));
    localStorage.setItem(
        "xihe-workspace",
        JSON.stringify({ id: WORKSPACE_ID, name: workspaceNameState.name }),
    );
    mockConfigFetch();
});

/**
 * 设置页头只保留「返回工作区」，不把新建会话作为本页的主操作。
 *
 * <p>jsdom 不求值 Tailwind、也没有真实排版，所以这里钉的是**结构性判据**：
 * ① 动作组在 sticky 页头内、标题同一行（不再占用内容区第一行）；
 * ② 页签容器与动作组是兄弟节点而非重叠（动作组没有任何 absolute/fixed 定位类）；
 * ③ 页头在 DOM 中先于页签容器 ⇒ 正常文档流自上而下，不覆盖页签命中区。</p>
 */

/**
 * 设置页整页横向溢出、页签被裁。
 * jsdom 无排版，不伪造 scrollWidth；只钉容器与页签的 `min-w-0`/横向滚动/当前页入视野声明，
 * 真实几何仍由 Chrome Beta 390 视口复验（审查已记录为真缺陷）。
 */

/**
 * 页面必须**自己确保** `/me/permissions` 投影被加载。
 *
 * <p><b>受影响的不是「非实例管理员的工作区 OWNER」</b> —— WS_OWNER 种子含 `workspace:admin`
 * （`SystemGrantPresetCatalog.java:211`）⇒ CP 的 `workspaceAdminOf` 会把任何真 OWNER 列进去
 * ⇒ `canWorkspaceAdmin` 为真 ⇒ 无投影也能管理（真账号实测复现不出）。**真正的判别条件是
 * `user.capabilities` 缺失或过期**；本 spec 的 `xihe-user` 夹具故意不带 capabilities，正是那一类。</p>
 */

/**
 * 技术标识收进「技术详情」。
 *
 * <p>承重方向：把 `workspaceId` / 原始 `executionMode` 放回首屏正文 ⇒ 第一条断言必红；
 * 把 `CollapsibleContent` 改成 `v-show`（折叠态仍在 DOM）⇒ 第二条断言必红。</p>
 */

/**
 * 搬回来的两个页签。
 *
 * 守两件事，缺一都不算数：
 * 1 **页签真的挂面板**（不是只有个空 div）；
 * 2 **权限门 prop 真的传下去** —— 搬家时漏过 `:readonly`，VIEWER 在资源页看到可编辑
 *   JSON 框。这里的 VIEWER 用例就是那次事故的机器守卫：把 `:readonly="!auth.canWriteWorkspace"`
 *   删掉 ⇒ `data-readonly` 变成 `"false"` ⇒ 红。
 */

describe("WorkspaceSettingsView — mcp / skills 页签", () => {
    it("?tab=mcp ⇒ 挂载本工作区 MCP 面板，OWNER 下 readonly=false", async () => {
        routeState.query = { tab: "mcp" };
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="ws-settings-mcp"]').exists()).toBe(true);
        const panel = wrapper.find('[data-testid="stub-mcp-panel"]');
        expect(panel.exists()).toBe(true);
        expect(panel.attributes("data-ws")).toBe(WORKSPACE_ID);
        expect(panel.attributes("data-readonly")).toBe("false");
        wrapper.unmount();
    });

    it("权限门承重：VIEWER ⇒ MCP 面板 readonly=true（去掉 :readonly 这条必红）", async () => {
        routeState.query = { tab: "mcp" };
        const wrapper = await mountView();
        // 本用例守的是**绑定**（模板是否把 !canWriteWorkspace 传到 readonly），不是取数路径；
        // 取数/角色解析在 auth store 自己的 spec 里钉。所以直接改 store 的工作区角色再等一次渲染。
        const { useAuthStore } = await import("../../../stores/auth");
        const auth = useAuthStore();
        auth.workspace = {
            ...(auth.workspace as Record<string, unknown>),
            workspaceRole: "VIEWER",
            canWrite: false,
        } as typeof auth.workspace;
        await flushPromises();

        expect(wrapper.find('[data-testid="stub-mcp-panel"]').attributes("data-readonly")).toBe(
            "true",
        );
        wrapper.unmount();
    });

    it("?tab=skills ⇒ 挂载本工作区技能面板（该面板无写面，故无 readonly prop 可传）", async () => {
        routeState.query = { tab: "skills" };
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="ws-settings-skills"]').exists()).toBe(true);
        const panel = wrapper.find('[data-testid="stub-skills-panel"]');
        expect(panel.exists()).toBe(true);
        expect(panel.attributes("data-ws")).toBe(WORKSPACE_ID);
        // 结构性说明：这个面板没有 readonly/disabled 面（写面未接线），门是 vacuous 而不是"已处理"。
        expect(panel.attributes("data-readonly")).toBeUndefined();
        wrapper.unmount();
    });

    it("?tab=audit ⇒ 挂载工作区治理日志面板", async () => {
        routeState.query = { tab: "audit" };
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="ws-settings-audit"]').exists()).toBe(true);
        const panel = wrapper.find('[data-testid="stub-governance-log-panel"]');
        expect(panel.exists()).toBe(true);
        expect(panel.attributes("data-ws")).toBe(WORKSPACE_ID);
        wrapper.unmount();
    });

    /**
     * 设置页主描述不能写「本工作区的常规信息**与成员**」——成员是一级页
     * （`/workspace/:id/members`，自带 `membersPageDesc`）⇒ 描述许诺了本页没有的能力。
     *
     * <p><b>承重方向</b>：把「与成员」/「and members」加回任一语言的 `workspace.settingsDesc` ⇒
     * 本用例必红；反向把整段描述删空也会红（下面钉了「信息量不许缩水」的三段文本）。
     * 刻意**不**改成「成员见成员页」这类指路句：该页左侧导航已有成员入口，再指一次是重复。</p>
     */
    describe("WorkspaceSettingsView — 描述文案与本页能力一致", () => {
        it("主描述不再许诺「与成员」，且两种语言同时守住", async () => {
            const wrapper = await mountView();
            const text = wrapper.text();

            expect(text).not.toContain("与成员");
            // 信息量不许缩水：配置层与资源层的去处仍在句子里（只删不实的那半句）。
            expect(text).toContain("本工作区的常规信息");
            expect(text).toContain("实例 / 工作区默认 / 个人");
            expect(text).toContain("资源区");
            wrapper.unmount();

            // en 侧不是"晚一步翻译"：同一循环把每个 locale 都断言一遍，
            // 只改 zh 会让这条红（两侧都要改）。
            for (const locale of i18n.global.availableLocales) {
                const messages = i18n.global.getLocaleMessage(locale) as {
                    workspace?: { settingsDesc?: string };
                };
                const desc = String(messages.workspace?.settingsDesc ?? "");
                expect(desc, "settingsDesc 不得再写 与成员 / and members: " + locale).not.toMatch(
                    /与成员|and members/,
                );
                expect(desc.length, "settingsDesc 不得为空: " + locale).toBeGreaterThan(20);
            }
        });
    });

    it("点页签把 ?tab= 写进 URL（可分享深链；general 作为默认页签省略）", async () => {
        routeState.query = { tab: "config" };
        const wrapper = await mountView();

        // 改用 vendor `Tabs` 后，**触发事件是 `mousedown`**。
        // **这是对 vendor 激活机制的依赖，不是行为判据**：
        //   reka `TabsTrigger` 的激活事件是 `mousedown`（`TabsTrigger.js:57` 的 `onMousedown`，
        //   配 `withModifiers(..., ["left"])` ⇒ 左键才生效），此外还有 `keydown` 的
        //   enter/space 与 `focus`（activationMode !== manual 时聚焦即切）。**没有 `click`**。
        // 「若上游改成 click/pointerdown」的后果：把本行换回 `trigger("click")`
        // 后本用例会红在下一行的 routerSpies 断言（`expected "vi.fn()" to be called with
        // arguments: [ { query: { tab: 'mcp' } } ]`），即症状会指向「切页没发生」而不是
        // 「事件名过期」—— 所以 vendor 升级时**必须回来看这一行**，别去查 switchTab 逻辑。
        // 判据本身与激活机制无关：同一句 `expect(routerSpies.push).toHaveBeenCalledWith({ query:
        // { tab: "mcp" } })`。
        await wrapper.find('[data-testid="ws-settings-tab-mcp"]').trigger("mousedown");
        expect(routerSpies.push).toHaveBeenCalledWith({ query: { tab: "mcp" } });
        wrapper.unmount();
    });

    it("旧 ?tab=mcp 不出现「迁到资源区」提示条（它已是真页签）", async () => {
        routeState.query = { tab: "mcp" };
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="ws-settings-resource-moved"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="ws-settings-mcp"]').exists()).toBe(true);
        wrapper.unmount();
    });
});
