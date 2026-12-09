import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import { i18n } from "../../../i18n";
import { useAuthStore } from "../../../stores/auth";
import { ORG_TREE_EXPANDED_KEY, orgUnitNames } from "../composables/useOrgUnitTree";

/**
 * PLAN-0773 M3（task-240）页面的机器判据：
 * ② 非成员 404 与缺原子 403 两条文案**不同**且各有单测（不许把 404 说成"没权限"）；
 * ③ 写面按钮 disabled 且点击**无请求**（不造可点入口）；
 * ⑥ 成员的 orgUnitId 显示**成员实际所在单元**（fixture 按真实语义造，不照抄父单元 id）。
 */

const ROOT = {
    id: "u-root",
    name: "研发部",
    parentId: null,
    depth: 0,
    hasChildren: true,
};
const CHILD = {
    id: "u-child",
    name: "平台组",
    parentId: "u-root",
    depth: 1,
    hasChildren: false,
};
const MEMBERS = [
    // 直属根单元的成员。
    {
        memberKind: "human",
        memberId: "m-1",
        orgUnitId: "u-root",
        displayName: "alice",
    },
    // 真实语义：成员实际坐在**子单元**（fixture 刻意不照抄父单元 id —— 卡面 ⑥ 的反例守卫）。
    {
        memberKind: "agent_principal",
        memberId: "m-2",
        orgUnitId: "u-child",
        displayName: "codebot",
    },
];

type FetchHandler = (url: URL, method: string) => { status: number; body: unknown };
let calls: string[] = [];
/** 与 calls 并行：task-136 起「开窗口」与「提交」要分开断言，光看路径分不出读/写。 */
let methods: string[] = [];

function mockFetch(handler: FetchHandler) {
    calls = [];
    methods = [];
    vi.spyOn(globalThis, "fetch").mockImplementation((input, init) => {
        const raw =
            typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
        const url = new URL(raw, "http://localhost");
        calls.push(url.pathname + url.search);
        methods.push((init?.method ?? "GET").toUpperCase());
        const { status, body } = handler(url, methods[methods.length - 1] ?? "GET");
        return Promise.resolve(
            new Response(JSON.stringify(body), {
                status,
                headers: { "content-type": "application/json" },
            }),
        );
    });
}

function happyHandler(url: URL) {
    // task-1407：抽屉动作现在会真的打开「改角色」写窗口 ⇒ 该窗口按真实路径读预设目录。
    // 夹具给空目录（不是 `{}`），否则 `roleCatalog.value.filter` 会在渲染期抛错。
    if (url.pathname.endsWith("/presets")) {
        return { status: 200, body: [] };
    }
    if (url.pathname.endsWith("/org-units")) {
        if (url.searchParams.get("parentId") === "u-root") {
            return { status: 200, body: { nodes: [CHILD] } };
        }
        return { status: 200, body: { nodes: [ROOT] } };
    }
    if (url.pathname.endsWith("/org-units/u-root/members")) {
        return { status: 200, body: { members: MEMBERS } };
    }
    return { status: 200, body: { nodes: [], members: [] } };
}

function grantOrgWrites() {
    const auth = useAuthStore();
    auth.selfPermissionsStatus = "ready";
    auth.selfPermissions = {
        userId: "u-1",
        instanceCapabilities: ["instance:admin"],
        instancePermissions: [
            { actionClass: "MANAGE_ROLES", resource: "*" },
            { actionClass: "MANAGE_ORG_UNIT_MEMBERS", resource: "*" },
        ],
        workspaces: [],
    };
}

/**
 * task-1010：本页不再挂 `AgentPrincipalsPanel`，只留一个 `RouterLink` 去实例设置
 * 「平台智能体」页。jsdom 里没有 router 注入 ⇒ 用透传属性的 `<a>` 替身，
 * 断言落在目标 route、可见文案与 href 三件事上，而不是替身自己的实现。
 */
const routerLinkStub = {
    name: "RouterLink",
    props: { to: { type: [Object, String], required: true } },
    template: "<a><slot /></a>",
};

async function mountView() {
    const { default: OrgMembersView } = await import("../pages/OrgMembersView.vue");
    const router = createRouter({
        history: createMemoryHistory(),
        routes: [{ path: "/members", component: { template: "<div />" } }],
    });
    await router.push("/members");
    await router.isReady();
    const wrapper = mount(OrgMembersView, {
        global: { plugins: [i18n, router], stubs: { RouterLink: routerLinkStub } },
        attachTo: document.body,
    });
    await flushPromises();
    return wrapper;
}

/** 选中根节点（点开根 → 点标签 = 选中），等成员列表落位。 */
async function selectRoot(wrapper: Awaited<ReturnType<typeof mountView>>) {
    if (!wrapper.find('[data-testid="org-tree-label-u-child"]').exists()) {
        await wrapper.get('[data-testid="org-tree-toggle-u-root"]').trigger("click");
        await flushPromises();
    }
    await wrapper.get('[data-testid="org-tree-label-u-root"]').trigger("click");
    await flushPromises();
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
    vi.restoreAllMocks();
    localStorage.setItem("xihe-token", "test-token");
    // task-922 A：单元名注册表是模块级单例（跨路由复用是有意的）；单测之间必须清空，
    // 否则前一个用例展开过的子单元会让"按需补名"的用例假绿（请求一次都没发也显示名字）。
    orgUnitNames.value = new Map();
});

describe("OrgMembersView — 智能体主体区块移除、只留设置入口（task-1010）", () => {
    it("负断言：页面不再渲染独立的「智能体主体」标题、列表与面板", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        // 旧区块的三个落点全部消失：段、标题、面板组件本身。
        expect(wrapper.find('[data-testid="org-members-agents"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="org-members-agents-title"]').exists()).toBe(false);
        expect(wrapper.findComponent({ name: "AgentPrincipalsPanel" }).exists()).toBe(false);
        // 可见文本里也不再有旧区块标题（防「删了 testid 但文案还在」的假移除）。
        // `settings.ia.resourceAgentPrincipals` 这个键已随本卡删除，故用字面量守一层；
        // 新入口用的是「平台智能体」，与本断言的旧词不冲突。
        expect(wrapper.text()).not.toContain("智能体主体");
        wrapper.unmount();
    });

    it("平台智能体入口已迁出组织成员页", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="org-members-agents-link"]').exists()).toBe(false);
        expect(wrapper.text()).not.toContain("平台智能体");
        wrapper.unmount();
    });
});

describe("OrgMembersView 主链路（PLAN-0773 M3-1/M3-2）", () => {
    it("选中单元 → 成员列表：tag 区分 + orgUnitId 显示成员实际所在单元（卡面 ⑥）", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        await selectRoot(wrapper);

        const rows = wrapper.findAll('[data-testid^="org-member-row-"]');
        expect(rows).toHaveLength(2);
        // tag 区分：人类 / 智能体两枚徽标各就各位。
        expect(wrapper.get('[data-testid="org-member-kind-m-1"]').text()).toBe("人类");
        expect(wrapper.get('[data-testid="org-member-kind-m-2"]').text()).toBe("智能体");
        // m-2 实际在子单元 ⇒ 显示「平台组」而不是父单元「研发部」（名字来自懒加载的子节点注册表）。
        expect(wrapper.get('[data-testid="org-member-unit-m-1"]').text()).toBe("研发部");
        expect(wrapper.get('[data-testid="org-member-unit-m-2"]').text()).toBe("平台组");
        wrapper.unmount();
    });

    it("行点击只选中、不收起子树（reka 行默认 select+toggle 的坑，已在组件里拦掉）", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        // 展开根单元 ⇒ 子节点行出现。task-1684 首访可能已经展开，先判态再点。
        if (!wrapper.find('[data-testid="org-tree-label-u-child"]').exists()) {
            await wrapper.get('[data-testid="org-tree-toggle-u-root"]').trigger("click");
            await flushPromises();
        }
        expect(wrapper.find('[data-testid="org-tree-label-u-child"]').exists()).toBe(true);

        // 点父单元标签 = 只选中：子树**不许**在同一击里收起（收起来右栏还显示子树成员，左右错位）。
        await wrapper.get('[data-testid="org-tree-label-u-root"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="org-tree-label-u-child"]').exists()).toBe(true);
        // 只有 chevron 能收起。
        await wrapper.get('[data-testid="org-tree-toggle-u-root"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="org-tree-label-u-child"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("「含下级」开关默认开；关掉后请求不再带 includeDescendants", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        await selectRoot(wrapper);

        const firstMembersCall = calls.find((c) => c.includes("/members"));
        expect(firstMembersCall).toContain("includeDescendants=true");

        // reka Switch 的 click 翻转属交互行为，jsdom 合成事件覆盖不到（同 MenuItem，见包
        // AGENTS「Reka UI 交互陷阱」）⇒ 在组件边界直接发 update:modelValue，断言的是本页契约：
        // 开关翻转 ⇒ 重新请求且 URL 参数随之变化。
        // task-922 A：reka 的 SwitchRoot 只认 modelValue/update:modelValue；此前绑
        // `checked`/`update:checked` 落在 $attrs，真实浏览器里开关只翻自己的内部态、模型不动
        // ⇒ 列值永远停在初始请求的结果。这里的事件名就是防该回归的契约。
        const switchComp = wrapper.findComponent(
            (await import("../../../components/ui/switch")).Switch,
        );
        switchComp.vm.$emit("update:modelValue", false);
        await vi.waitFor(
            () => {
                expect(calls.filter((c) => c.includes("/members"))).toHaveLength(2);
            },
            { timeout: 1000, interval: 20 },
        );
        const membersCalls = calls.filter((c) => c.includes("/members"));
        expect(membersCalls[1]).not.toContain("includeDescendants");
        wrapper.unmount();
    });

    /**
     * task-922 A：成员行只带 `orgUnitId`，而树是懒加载的 —— 子单元没展开过就不在
     * `orgUnitNames` 里，列里会退回 UUID。判据：**不展开树**也要显示子单元名称，且为名字
     * 补发的是 `parentId` 查询（不是猜 id、不是把 UUID 截短）。
     */
    it("未展开的子单元也显示名称：所在单元列不出现 UUID（task-922 A）", async () => {
        // task-1684 起首访默认展开根 + 第 1 层；本用例专门守「树没展开时」的名字解析，
        // 用显式空展开集模拟用户已把树收起。
        localStorage.setItem(ORG_TREE_EXPANDED_KEY, "[]");
        mockFetch(happyHandler);
        const wrapper = await mountView();

        // 只点标签选中根单元 —— 刻意不点 chevron，子单元 u-child 从未加载过。
        await wrapper.get('[data-testid="org-tree-label-u-root"]').trigger("click");
        await vi.waitFor(
            () => {
                expect(
                    wrapper.get('[data-testid="org-member-unit-m-2"]').text(),
                    "子单元名字必须由成员表的按需解析补齐",
                ).toBe("平台组");
            },
            { timeout: 1000, interval: 20 },
        );
        expect(wrapper.get('[data-testid="org-member-unit-m-2"]').text()).not.toContain("u-child");
        expect(calls).toContain("/api/v1/org-units?parentId=u-root");

        // 再展开树（正常懒加载）列值不得跳变。
        await wrapper.get('[data-testid="org-tree-toggle-u-root"]').trigger("click");
        await flushPromises();
        expect(wrapper.get('[data-testid="org-member-unit-m-2"]').text()).toBe("平台组");
        wrapper.unmount();
    });

    /**
     * task-33 第二段：标签措辞与"这是否会被记住"两件事的机器判据。
     *
     * <p>① 「含下级」改「含子单元成员」后，光看视觉会以为「层级」含混 —— 标签要带 `title` 把
     * 语义讲全（嵌套任意层级都算进来，不只是直接子级）。② 开关**刻意不持久化**（见
     * `OrgUnitMemberList.vue` 的注释）：它一旦被记住，"上次关过"就会变成用户想不起来的隐性状态，
     * 从而**重新制造**本卡要修的体验。这两条都不是靠读代码能守住的 —— 有人加一行
     * `useLocalStorage` 或删掉 title，任何用例都不会红。</p>
     */
    it("标签带 title 讲全语义，且开关翻转不写 localStorage（刻意不持久化）", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        await selectRoot(wrapper);

        const label = wrapper.get('[id^="org-member-descendants-label-"]');
        expect(label.text()).toBe("含子单元成员");
        // 非空即"不是裸 key"：vue-i18n 缺键时渲染的是 `orgMembers.includeDescendantsTitle` 字面量。
        const title = label.element.parentElement?.getAttribute("title") ?? "";
        expect(title, "标签缺 title 或 key 未落地").toBe(
            i18n.global.t("orgMembers.includeDescendantsTitle"),
        );

        const switchComp = wrapper.findComponent(
            (await import("../../../components/ui/switch")).Switch,
        );
        switchComp.vm.$emit("update:modelValue", false);
        await flushPromises();

        const persisted = Object.keys(localStorage).filter(
            (key) =>
                /descendant|下级|子单元/i.test(key) ||
                /descendant/i.test(localStorage.getItem(key) ?? ""),
        );
        expect(persisted, "开关被持久化了 —— 这会重新制造「上次关过」的隐性状态").toEqual([]);
        wrapper.unmount();
    });

    /**
     * task-1449 后写入口已下沉到树行与成员表 footer；打开行内编辑器仍是纯本地状态，
     * 写请求只在提交时发。
     */
    it("行内写入口都可点，且打开编辑器不发任何请求", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        await selectRoot(wrapper);
        const requestsAfterLoad = calls.length;

        const ids = [
            "org-tree-add-child-u-root",
            "org-tree-rename-u-root",
            "org-member-add-new",
            "org-member-add-existing",
        ];
        for (const id of ids) {
            const button = wrapper.get(`[data-testid="${id}"]`);
            expect(button.attributes("disabled"), `${id} 仍是 disabled`).toBeUndefined();
        }

        await wrapper.get('[data-testid="org-tree-add-child-u-root"]').trigger("click");
        await flushPromises();
        // 打开行内编辑器只是本地状态：一个请求都不发（写请求只在提交时发）。
        expect(calls.length).toBe(requestsAfterLoad);
        expect(wrapper.find('[data-testid="org-tree-node-name-u-root"]').exists()).toBe(true);
        wrapper.unmount();
    });

    /** J5：写成功后**不本地插节点**，只 bump 刷新令牌让树重新取数。 */
    it("新建子单元：提交打 POST /org-units，成功后重取读面而不是本地插节点", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        await selectRoot(wrapper);
        const before = methods.length;
        await wrapper.get('[data-testid="org-tree-add-child-u-root"]').trigger("click");
        await flushPromises();

        await wrapper.get('[data-testid="org-tree-node-name-u-root"]').setValue("数据平台");
        await flushPromises();

        await wrapper.get('[data-testid="org-tree-node-submit-u-root"]').trigger("click");
        await vi.waitFor(() => {
            expect(methods.slice(before)).toContain("POST");
        });
        // 树重新 loadRoots（写后重取），而不是把新单元塞进本地 map。
        await vi.waitFor(() => {
            const reloads = calls.filter(
                (call) => call.startsWith("/api/v1/org-units") && !call.includes("parentId="),
            ).length;
            expect(reloads).toBeGreaterThan(1);
        });
        wrapper.unmount();
    });

    /**
     * 揭示路径（真栈 2026-11-21 实测的坑）：新单元挂在选中单元下，若该单元在树上是收起的，
     * 重取之后新节点仍然不出现 —— 用户只看到「已提交」却找不到东西。页面在 create 成功后
     * 让树展开父单元，节点本身仍然来自服务端读面（J5：不往本地塞节点）。
     */
    it("新建子单元后自动展开父单元：新节点来自重取的读面，不是本地插入", async () => {
        // task-1684 首访默认展开；本用例要守的是「原本收起时」写后揭示，显式模拟收起态。
        localStorage.setItem(ORG_TREE_EXPANDED_KEY, "[]");
        const created = {
            id: "u-new",
            name: "数据平台",
            parentId: "u-root",
            depth: 1,
            hasChildren: false,
        };
        let posted = false;
        mockFetch((url, method) => {
            if (url.pathname.endsWith("/org-units") && method === "POST") {
                posted = true;
                return { status: 201, body: { id: "u-new", path: "u-root.u-new" } };
            }
            if (url.pathname.endsWith("/org-units")) {
                if (url.searchParams.get("parentId") === "u-root") {
                    return { status: 200, body: { nodes: posted ? [CHILD, created] : [CHILD] } };
                }
                return { status: 200, body: { nodes: [ROOT] } };
            }
            if (url.pathname.endsWith("/org-units/u-root/members")) {
                return { status: 200, body: { members: MEMBERS } };
            }
            return { status: 200, body: { nodes: [], members: [] } };
        });
        const wrapper = await mountView();
        // 刻意不展开根：childrenLoaded=false ⇒ 重取时 ensureChildren 不会覆盖到 u-root。
        await wrapper.get('[data-testid="org-tree-label-u-root"]').trigger("click");
        await flushPromises();
        await wrapper.get('[data-testid="org-tree-add-child-u-root"]').trigger("click");
        await flushPromises();
        await wrapper.get('[data-testid="org-tree-node-name-u-root"]').setValue("数据平台");
        await flushPromises();
        await wrapper.get('[data-testid="org-tree-node-submit-u-root"]').trigger("click");
        await vi.waitFor(() => {
            expect(wrapper.find('[data-testid="org-tree-label-u-new"]').exists()).toBe(true);
        });
        wrapper.unmount();
    });
});

describe("OrgMembersView 404 ⇔ 403 双文案（卡面 ②：不许混用）", () => {
    it("404 ORG_UNIT_NOT_FOUND（非成员）⇒ 「无法查看组织单元」，不出现「缺权限」文案", async () => {
        mockFetch((url) => {
            if (url.pathname.endsWith("/org-units") && !url.searchParams.get("parentId")) {
                return { status: 200, body: { nodes: [ROOT] } };
            }
            if (url.searchParams.get("parentId") === "u-root") {
                return { status: 200, body: { nodes: [CHILD] } };
            }
            return {
                status: 404,
                body: {
                    status: 404,
                    code: "ORG_UNIT_NOT_FOUND",
                    detail: "not visible",
                    requestId: "r",
                },
            };
        });
        const wrapper = await mountView();
        await selectRoot(wrapper);

        const error = wrapper.get('[data-testid="org-member-error"]');
        expect(error.text()).toContain("无法查看组织单元");
        expect(error.text()).not.toContain("READ_ORG_UNIT_MEMBERS");
        expect(error.text()).not.toContain("缺少读取权限");
        wrapper.unmount();
    });

    it("403 FORBIDDEN（缺原子）⇒ 「缺少读取权限」并点名 READ_ORG_UNIT_MEMBERS，不出现 404 文案", async () => {
        mockFetch((url) => {
            if (url.pathname.endsWith("/org-units") && !url.searchParams.get("parentId")) {
                return { status: 200, body: { nodes: [ROOT] } };
            }
            if (url.searchParams.get("parentId") === "u-root") {
                return { status: 200, body: { nodes: [CHILD] } };
            }
            return {
                status: 403,
                body: { status: 403, code: "FORBIDDEN", detail: "denied", requestId: "r" },
            };
        });
        const wrapper = await mountView();
        await selectRoot(wrapper);

        const error = wrapper.get('[data-testid="org-member-error"]');
        expect(error.text()).toContain("缺少读取权限");
        expect(error.text()).toContain("READ_ORG_UNIT_MEMBERS");
        expect(error.text()).not.toContain("无法查看组织单元");
        wrapper.unmount();
    });
});

/**
 * task-33（用户截图报障）：层级缩进 + 层级语义。
 *
 * <p>症状：研发部 / 数据部 / 分析组 三行左对齐无差别。根因不是数据（`分析组` 的 parentId 确实是
 * `数据部`）而是渲染：本页**只有 loading / error 占位行**做缩进，正常行一处都没有。</p>
 *
 * <p>判据（可复算）：depth d 的行首文字缩进 = `INDENT_BASE + d * INDENT_STEP` = 8 / 24 / 40 px；
 * 行容器的 `aria-level` = 1 / 2 / 3。**注意 `aria-level` 是 reka 自己设的**
 * （`reka-ui@2.11.0 dist/Tree/TreeItem.js:141` 的 `"aria-level": __props.level`，`level` 为 1 基），
 * 不是我们绑的 —— 这里断言它是**防回归**：①`v-bind="fi.bind"` 必须继续把 `level` 传下去
 * （漏传 ⇒ 属性消失）；②将来若有人想在页面上覆盖它，会立刻红。</p>
 */
describe("OrgMembersView 层级缩进与 aria-level（task-33）", () => {
    const D_ROOT = { id: "d-root", name: "研发部", parentId: null, depth: 0, hasChildren: true };
    const D_CHILD = {
        id: "d-child",
        name: "平台组",
        parentId: "d-root",
        depth: 1,
        hasChildren: true,
    };
    const D_GRAND = {
        id: "d-grand",
        name: "存储组",
        parentId: "d-child",
        depth: 2,
        hasChildren: false,
    };

    function deepHandler(url: URL) {
        if (url.pathname.endsWith("/org-units")) {
            const parentId = url.searchParams.get("parentId");
            if (parentId === "d-root") return { status: 200, body: { nodes: [D_CHILD] } };
            if (parentId === "d-child") return { status: 200, body: { nodes: [D_GRAND] } };
            return { status: 200, body: { nodes: [D_ROOT] } };
        }
        return { status: 200, body: { members: [] } };
    }

    /** 展开到三层都可见。 */
    async function expandAll(wrapper: Awaited<ReturnType<typeof mountView>>) {
        if (!wrapper.find('[data-testid="org-tree-label-d-child"]').exists()) {
            await wrapper.get('[data-testid="org-tree-toggle-d-root"]').trigger("click");
            await flushPromises();
        }
        if (!wrapper.find('[data-testid="org-tree-label-d-grand"]').exists()) {
            await wrapper.get('[data-testid="org-tree-toggle-d-child"]').trigger("click");
            await flushPromises();
        }
    }

    // task-135 J3：步长 16 → 24。真实数据只有深度 0/1 两档（默认组织 + task42probe），
    // 16px 的位移被行容器 px-2 与 28px chevron 列稀释掉，肉眼看不出缩进（用户截图报障）。
    // task-922 B：缩进从 label 改挂整行 —— 否则折叠箭头（层级最显眼的标志）逐行对齐。
    it("缩进随层级递增：行 padding-left 8 / 32 / 56 px，label 不再二次缩进", async () => {
        mockFetch(deepHandler);
        const wrapper = await mountView();
        await expandAll(wrapper);

        const rowOf = (key: string) =>
            wrapper.get(`[data-testid="org-tree-node-${key}"]`).attributes("style") ?? "";
        const labelOf = (key: string) =>
            wrapper.get(`[data-testid="org-tree-label-${key}"]`).attributes("style") ?? "";

        // 缩进挂在整行：chevron 与文字一起右移；背景仍铺满整行（padding 不是 margin）。
        expect(rowOf("d-root")).toContain("padding-left: 8px");
        expect(rowOf("d-child")).toContain("padding-left: 32px");
        expect(rowOf("d-grand")).toContain("padding-left: 56px");
        expect(labelOf("d-root")).not.toContain("padding-left");
        expect(labelOf("d-child")).not.toContain("padding-left");
        expect(labelOf("d-grand")).not.toContain("padding-left");
        wrapper.unmount();
    });

    // task-135 J3 后半：层级光靠文字起点差不够（同色同重的文字在窄树里仍然糊），
    // 每层再加一条 1px 引导线，落在**祖先缩进带的中点**：8 + i*24 + 12 ⇒ 20 / 44。
    // 数值必须与 INDENT_STEP/INDENT_BASE 同源——这条断言就是防"改步长忘了改线"。
    it("每层一条引导线：8 + i*24 + 12 ⇒ 20 / 44，根层没有线", async () => {
        mockFetch(deepHandler);
        const wrapper = await mountView();
        await expandAll(wrapper);

        const guidesOf = (key: string) =>
            wrapper
                .get(`[data-testid="org-tree-node-${key}"]`)
                .findAll("[data-guide-line]")
                .map((el) => el.attributes("style") ?? "");

        expect(guidesOf("d-root")).toHaveLength(0);
        expect(guidesOf("d-child")).toEqual([expect.stringContaining("left: 20px")]);
        expect(guidesOf("d-grand")).toEqual([
            expect.stringContaining("left: 20px"),
            expect.stringContaining("left: 44px"),
        ]);
        // 线是装饰：对 AT 隐藏、不吃指针，否则点标签被线吞掉、读屏会念无意义的 span。
        for (const key of ["d-child", "d-grand"]) {
            const lines = wrapper
                .get(`[data-testid="org-tree-node-${key}"]`)
                .findAll("[data-guide-line]");
            for (const line of lines) {
                expect(line.attributes("aria-hidden")).toBe("true");
                expect(line.classes()).toEqual(
                    expect.arrayContaining([
                        "pointer-events-none",
                        "absolute",
                        "w-px",
                        "bg-border",
                    ]),
                );
            }
        }
        wrapper.unmount();
    });

    it("aria-level = 1 / 2 / 3（reka 由 level 派生，我们只钉不覆盖）", async () => {
        mockFetch(deepHandler);
        const wrapper = await mountView();
        await expandAll(wrapper);

        const levelOf = (key: string) =>
            wrapper.get(`[data-testid="org-tree-node-${key}"]`).attributes("aria-level");

        // 注：`org-tree-node-*` 这条 testid 的**权威断言在浏览器侧**
        // （`e2e/mock/task33-org-tree-indent.spec.ts`）。这里只在 `levelOf` 里顺带用到它 ——
        // 同一事实不在 jsdom 再断言一次，否则"谁是权威"会变模糊（Lead 裁定）。
        expect(levelOf("d-root")).toBe("1");
        expect(levelOf("d-child")).toBe("2");
        expect(levelOf("d-grand")).toBe("3");

        // task-10 / batch-2 ④（触控）：展开 chevron 的命中区必须 ≥24×24（SC 2.5.8）。
        // `--spacing` = Tailwind 默认 4px 步进（`@theme` 默认值；main.css:290 密度说明、
        // :367-381 记 D-1842 删掉了此前的 0.21875rem=3.5px 覆盖）⇒ `min-h-7` = 7 步 = 28px，
        // 比下限多出的 4px 是余量；`h-6`/`size-6` = 24px 恰好压在下限上（零余量），故仍禁。
        // jsdom 不求值 Tailwind ⇒ 钉类名，真实 rect 由浏览器侧 rect 导出（task-51）复核。
        const toggles = wrapper.findAll('[data-testid^="org-tree-toggle-"]');
        expect(toggles.length).toBeGreaterThan(0);
        for (const toggle of toggles) {
            expect(toggle.classes()).toEqual(expect.arrayContaining(["min-h-7", "min-w-7"]));
            expect(toggle.classes()).not.toContain("h-6");
        }
        // 叶子行没有 chevron，但仍占同宽（否则父子行文字起点差 12px：w-7 = 28 与 size-4 = 16 的差）。
        expect(wrapper.get('[data-testid="org-tree-node-d-root"]').html()).toContain("min-w-7");
        wrapper.unmount();
    });

    // task-84：/members 自渲染 main，skip-link 的目标就钉在这里。
    // 断言落在**标签名 + 全局 id + 可编程聚焦**上，不测 class —— class 变了不影响无障碍，
    // 而这三件里任何一件掉出来，跳过链接就退化成「只滚动」。
    it("页面根是 main 地标，且是 skip-link 的可聚焦目标", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        const mains = wrapper.findAll("main");
        expect(mains).toHaveLength(1);
        const main = mains[0];
        expect(main.element.tagName).toBe("MAIN");
        expect(main.attributes("id")).toBe("main-content");
        expect(main.attributes("tabindex")).toBe("-1");
        // 锚点必须能在文档里被解析到同一个节点（skip-link 的 href 指向的就是它）。
        expect(document.getElementById("main-content")).toBe(main.element);
        // tabindex="-1" 的语义是「可编程聚焦、不进 Tab 序」：focus() 后必须真的拿到焦点。
        (main.element as HTMLElement).focus();
        expect(document.activeElement).toBe(main.element);
        wrapper.unmount();
    });
});

/**
 * task-135：本页是**直挂 ModuleStage 的顶层路由页**（router/index.ts 的 /members 记录无 layout），
 * 而 ModuleStage 是 overflow-hidden 的裁剪盒 ⇒ 页面根不声明滚动就永远滚不动（用户报障 ①）。
 * 两条判据都是**结构契约**；jsdom 不求值 Tailwind，故这里钉类名，真实几何（scrollTop 可动、
 * scrollHeight > clientHeight、两栏 rect 等高）由 evidence/2026-11-20-org-members-layout 的真机读数
 * 与 e2e 复核——在 jsdom 里假造 scrollHeight 只会得到一条永远绿的假断言。
 */
describe("OrgMembersView — 自持滚动与两栏等高（task-135）", () => {
    it("页面根是固定工作台，滚动交给成员表内部容器", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        const main = wrapper.get('[data-testid="org-members-page"]');
        expect(main.classes()).toEqual(
            expect.arrayContaining(["flex", "flex-col", "flex-1", "min-h-0", "overflow-hidden"]),
        );
        expect(main.classes()).not.toContain("min-h-full");
        expect(
            wrapper.find('[data-testid="org-member-list"] .overflow-y-auto').exists(),
            "成员表内部必须保留自己的滚动容器",
        ).toBe(true);
        wrapper.unmount();
    });

    it("两栏沿用可拖拽工作台布局，树与成员表共享剩余高度", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        const treeScope = wrapper.get('[data-testid="org-tree-scope"]');
        const workspace = wrapper.get('[data-testid="org-members-workspace"]');
        expect(workspace.classes()).toEqual(
            expect.arrayContaining(["flex", "min-h-0", "w-full", "flex-1", "gap-4"]),
        );
        expect(workspace.classes()).toContain("max-lg:flex-col");
        expect(treeScope.attributes("style")).toContain("width:");
        expect(treeScope.classes()).toContain("min-h-0");
        expect(wrapper.find('[data-testid="org-tree-resizer"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="org-member-list"]').classes()).toContain("h-full");
        wrapper.unmount();
    });
});

/**
 * task-1400 M2 / M3 / M6：三条都是「状态没接到渲染」的同一族缺陷 —— 选中态是死变量、
 * 进页不选单元、展开集只恢复 id 不补拉数据。断言落在用户可见/可读的属性上。
 */
describe("OrgMembersView — 选中态 / 默认选中 / 展开恢复（task-1400）", () => {
    it("M2：进页自动选中的行同时带 data-selected 与 aria-selected（不再是死变量）", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        const row = wrapper.get('[data-testid="org-tree-node-u-root"]');
        expect(row.attributes("data-selected")).toBeDefined();
        expect(row.attributes("aria-selected")).toBe("true");
        // 左侧 2px 指示条与浅底/加粗一起构成 DEV-011 §10 的必需形态。
        expect(row.find("[data-selected-indicator]").exists()).toBe(true);
        wrapper.unmount();
    });

    it("M3：进页默认选中根单元 ⇒ 首屏直接出成员表，不再停在「请选择单元」空态", async () => {
        mockFetch(happyHandler);
        const wrapper = await mountView();
        expect(wrapper.find('[data-testid="org-member-hint"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="org-member-table"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="org-member-row-m-1"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("M6：localStorage 里已有展开集 ⇒ 不点 chevron 也会补拉并渲染子节点", async () => {
        localStorage.setItem(ORG_TREE_EXPANDED_KEY, JSON.stringify(["u-root"]));
        mockFetch(happyHandler);
        const wrapper = await mountView();
        // 反证：当前实现若只恢复 id 不补拉，这里必然找不到子节点（且 parentId 请求数为 0）。
        expect(calls.some((path) => path.includes("parentId=u-root"))).toBe(true);
        expect(wrapper.find('[data-testid="org-tree-label-u-child"]').exists()).toBe(true);
        wrapper.unmount();
    });
});

/**
 * task-1449 后「改角色」从详情抽屉跳回成员行内角色编辑器：抽屉关闭，编辑态只保留一处。
 */
describe("OrgMembersView — 详情动作跳到行内角色编辑", () => {
    it("点「改角色」⇒ 详情关闭、该成员角色编辑器打开", async () => {
        grantOrgWrites();
        mockFetch(happyHandler);
        const wrapper = await mountView();
        await selectRoot(wrapper);

        await wrapper.get('[data-testid="org-member-open-m-1"]').trigger("click");
        await flushPromises();
        expect(document.body.querySelector('[data-testid="org-member-detail"]')).toBeTruthy();

        await wrapper.get('[data-testid="org-member-detail-change-role"]').trigger("click");
        await flushPromises();

        expect(document.body.querySelector('[data-testid="org-member-detail"]')).toBeNull();
        await vi.waitFor(() => {
            expect(
                document.body.querySelector('[data-testid="org-member-role-save-m-1"]'),
            ).toBeTruthy();
        });
        wrapper.unmount();
    });
});

describe("OrgMembersView — WUI-013 member semantics", () => {
    it("uses the authorization-preset column and gives Agents no workspace-scope placeholder", async () => {
        grantOrgWrites();
        mockFetch(happyHandler);
        const wrapper = await mountView();
        await selectRoot(wrapper);

        const table = wrapper.get('[data-testid="org-member-table"]');
        expect(table.text()).toContain(i18n.global.t("orgMembers.colRole"));
        expect(table.text()).not.toContain("角色");
        expect(table.text()).not.toContain("工作区范围");
        expect(wrapper.get('[data-testid="org-member-role-none-m-2"]').text()).toBe("—");

        wrapper.unmount();
    });
});
