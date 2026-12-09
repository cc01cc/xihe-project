/**
 * 选择面：BL-172 回归护栏 + PLAN-0614 M2（空态可操作）。
 *
 * BL-172：旧 `onMounted` 在"tab 上下文已存在"时 `router.replace(...)` 后**直接 return**，而
 * `loading` 的唯一复位点在那条路径后面的 `finally` 里 ⇒ 弹回选择面后永久停在"正在加载工作区…"。
 *
 * PLAN-0614 M2：注册不再自动建工作区 ⇒ 空态必须可操作（「创建你的第一个工作区」→ 既有创建
 * 对话框 → 建成后刷新列表并进入新工作区）。这里把"空态 → 建 → 进入"整条链固化成用例。
 *
 * task-38（用户 2026-11-20 11:32 裁定）：本页升级成**工作台详情页** —— 主操作两枚（新建会话 /
 * 新建工作区）、最近的独立会话（实数据索引，最多 5 条）、全局跳转三入口。新增面在文件末尾成组覆盖。
 */
import { beforeEach, describe, expect, it, vi } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import WorkspacePicker from "../WorkspacePicker.vue";
import type * as apiModule from "../../composables/api";
import { WORKSPACE_PICKER_PATH, standaloneChatPath } from "../../lib/routes";
import { shortId } from "../../lib/shortId";

const mocks = vi.hoisted(() => ({
    replace: vi.fn<(to: unknown) => Promise<void>>(),
    push: vi.fn<(to: unknown) => Promise<void>>(),
    listWorkspaces: vi.fn<() => Promise<unknown[]>>(),
    getWorkspacelessSessions: vi.fn<() => Promise<unknown>>(),
    writeTabWorkspace: vi.fn<(ws: unknown) => void>(),
    clearTabWorkspace: vi.fn<() => void>(),
    tabWorkspaceId: { value: null as string | null },
    // task-147：`?create=1` 深链的读取点在本页，用例需要按场景换 query
    // （固定成 `{}` 就只能测「没有深链」那一半）。
    routeQuery: {} as Record<string, unknown>,
    redirectedFrom: null as { path: string } | null,
}));

vi.mock("vue-router", () => ({
    useRouter: () => ({ replace: mocks.replace, push: mocks.push }),
    // task-412：`44d2e7e14`（task-365 A/B/C-1）给选择面加了 `?create=1` 深链 ⇒
    // 组件开始读 `useRoute()`，而本 mock 只给了 useRouter ⇒ 9 条用例在 setup 处就红
    // （No "useRoute" export is defined on the "vue-router" mock）。本文件的用例都由
    // **按钮**驱动创建对话框，不走 query 深链，所以空 query 是忠实的最小 stub。
    useRoute: () => ({ query: mocks.routeQuery, redirectedFrom: mocks.redirectedFrom }),
    // 选择面静态 import 了创建对话框 → 其依赖链会加载 `stores/auth` → `router/index.ts`，
    // 那里在模块求值时调用 `createRouter`/`createWebHistory`，所以 mock 必须提供最小实现。
    createRouter: () => ({
        beforeEach: () => undefined,
        // task-111：router/index.ts 模块级注册 afterEach，替身必须带齐同形方法。
        afterEach: () => undefined,
        push: async () => undefined,
        replace: async () => undefined,
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
}));

vi.mock("../../composables/api", async () => {
    const actual = await vi.importActual<typeof apiModule>("../../composables/api");
    return {
        ...actual,
        api: {
            listWorkspaces: () => mocks.listWorkspaces(),
            getWorkspacelessSessions: () => mocks.getWorkspacelessSessions(),
        },
    };
});

vi.mock("../../lib/workspaceContext", () => ({
    readTabWorkspaceId: () => mocks.tabWorkspaceId.value,
    readTabWorkspace: () =>
        mocks.tabWorkspaceId.value ? { id: mocks.tabWorkspaceId.value, name: "Chosen" } : null,
    writeTabWorkspace: (ws: unknown) => mocks.writeTabWorkspace(ws),
    clearTabWorkspace: () => mocks.clearTabWorkspace(),
}));

/**
 * 只替 `useI18n`（组件取词那一处），**其余保持真实**（`importOriginal`）。
 *
 * <p>task-52 起 `stores/session.ts` 从 `../i18n` 取 `i18n.global.t` 作默认会话标题
 * （默认参数在 store 里，没有组件实例可注入），而 `../i18n` 模块初始化会调用
 * `createI18n` —— 整块 mock 掉 `vue-i18n` 就把它也换成 undefined，报
 * `No "createI18n" export is defined on the "vue-i18n" mock`，**整份 spec 收集失败**
 * （不是某条用例红，是 "no tests"）。这也正是 vitest 提示用 `importOriginal` 的场景：
 * 要替一个导出、不是要重造整个模块。</p>
 */
vi.mock("vue-i18n", async (importOriginal) => ({
    ...(await importOriginal()),
    // task-1132：新增用例要看到 `shortId` 的插值参数（工作区 8 位短码）。
    // 不传参数时仍返回 key 本身 ⇒ 既有断言逐字不变。
    useI18n: () => ({
        t: (key: string, params?: Record<string, unknown>) =>
            params ? `${key}:${JSON.stringify(params)}` : key,
    }),
}));

/** 用桩替换真实创建对话框：只暴露 open / close / created 三个契约点。 */
const CreateDialogStub = {
    name: "WorkspaceCreateDialog",
    props: { open: { type: Boolean, default: false } },
    emits: ["close", "created"],
    template: '<div data-testid="create-dialog-stub" :data-open="String(open)" />',
};

/** task-38：独立会话对话框与左栏「新建会话（独立）」是同一个组件 ⇒ 同样只桩契约点。 */
const StandaloneDialogStub = {
    name: "StandaloneSessionDialog",
    props: { show: { type: Boolean, default: false } },
    emits: ["close", "created"],
    template: '<div data-testid="standalone-dialog-stub" :data-show="String(show)" />',
};

function mountPicker() {
    return mount(WorkspacePicker, {
        global: {
            stubs: {
                WorkspaceCreateDialog: CreateDialogStub,
                StandaloneSessionDialog: StandaloneDialogStub,
            },
        },
    });
}

const NEW_ID = "33333333-3333-3333-3333-333333333333";

describe("WorkspacePicker", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        mocks.replace.mockReset().mockResolvedValue(undefined);
        mocks.push.mockReset().mockResolvedValue(undefined);
        mocks.listWorkspaces.mockReset();
        // task-38：默认「没有独立会话」—— 本文件大部分用例不关心那一块，空数组让它整块不渲染。
        mocks.getWorkspacelessSessions.mockReset().mockResolvedValue({ sessions: [] });
        mocks.writeTabWorkspace.mockReset();
        mocks.clearTabWorkspace.mockReset();
        mocks.tabWorkspaceId.value = null;
        mocks.redirectedFrom = null;
        for (const key of Object.keys(mocks.routeQuery)) delete mocks.routeQuery[key];
    });

    it("BL-172: 清掉过期 tab 上下文后再重定向", async () => {
        mocks.tabWorkspaceId.value = "11111111-1111-1111-1111-111111111111";
        mocks.listWorkspaces.mockResolvedValue([]);

        mountPicker();
        await flushPromises();

        expect(mocks.clearTabWorkspace).toHaveBeenCalled();
        expect(mocks.replace).toHaveBeenCalledWith({
            name: "workbench-workspace",
            params: { workspaceId: "11111111-1111-1111-1111-111111111111" },
        });
    });

    it("BL-172: 重定向失败时退回列表，不留在 loading", async () => {
        mocks.tabWorkspaceId.value = "11111111-1111-1111-1111-111111111111";
        mocks.replace.mockRejectedValueOnce(new Error("bounced"));
        mocks.listWorkspaces.mockResolvedValue([{ id: NEW_ID, name: "Second" }]);

        const wrapper = mountPicker();
        await flushPromises();

        expect(mocks.listWorkspaces).toHaveBeenCalled();
        expect(wrapper.get('[data-testid="workspace-picker"]').text()).not.toContain(
            "workspacePicker.loading",
        );
        expect(wrapper.find(`[data-testid="workspace-picker-item-${NEW_ID}"]`).exists()).toBe(true);
    });

    it("显式 picker 入口不读 tab 上下文：保留选择面并真实渲染列表", async () => {
        mocks.tabWorkspaceId.value = "11111111-1111-1111-1111-111111111111";
        mocks.redirectedFrom = { path: WORKSPACE_PICKER_PATH };
        mocks.listWorkspaces.mockResolvedValue([{ id: NEW_ID, name: "Explicit picker target" }]);

        const wrapper = mountPicker();
        await flushPromises();

        expect(mocks.clearTabWorkspace).not.toHaveBeenCalled();
        expect(mocks.replace).not.toHaveBeenCalled();
        expect(mocks.listWorkspaces).toHaveBeenCalled();
        expect(wrapper.find('[data-testid="workspace-picker"]').exists()).toBe(true);
        expect(wrapper.find(`[data-testid="workspace-picker-item-${NEW_ID}"]`).exists()).toBe(true);
        expect(mocks.writeTabWorkspace).not.toHaveBeenCalled();

        await wrapper.get(`[data-testid="workspace-picker-item-${NEW_ID}"]`).trigger("click");
        await flushPromises();

        expect(mocks.writeTabWorkspace).toHaveBeenCalledWith(
            expect.objectContaining({ id: NEW_ID, name: "Explicit picker target" }),
        );
        expect(mocks.push).toHaveBeenCalledWith(`/workbench/${NEW_ID}`);
    });

    // ── BL-540：副标题只在「真的多于一个工作区」时出现 ────────────────────────
    it("BL-540: 单工作区时不渲染「属于多个工作区」的副标题", async () => {
        mocks.listWorkspaces.mockResolvedValue([{ id: NEW_ID, name: "Only one" }]);

        const wrapper = mountPicker();
        await flushPromises();

        expect(wrapper.find(`[data-testid="workspace-picker-item-${NEW_ID}"]`).exists()).toBe(true);
        expect(wrapper.text(), "单工作区账号不该被告知属于多个工作区").not.toContain(
            "workspacePicker.subtitle",
        );
        expect(wrapper.text()).toContain("workspacePicker.title");
    });

    it("种子默认名走本地化标签，用户改名后显示真实名称", async () => {
        const renamedId = "44444444-4444-4444-4444-444444444444";
        mocks.listWorkspaces.mockResolvedValue([
            { id: NEW_ID, name: "Default workspace" },
            { id: renamedId, name: "研发工作区" },
        ]);

        const wrapper = mountPicker();
        await flushPromises();

        const seeded = wrapper.get(`[data-testid="workspace-picker-item-${NEW_ID}"]`);
        expect(seeded.text()).toContain("workspace.defaultName");
        expect(seeded.text()).not.toContain("Default workspace");
        expect(wrapper.get(`[data-testid="workspace-picker-item-${renamedId}"]`).text()).toContain(
            "研发工作区",
        );
    });

    it("BL-540: 多工作区时保留副标题（正向对照，避免上一条恒真）", async () => {
        mocks.listWorkspaces.mockResolvedValue([
            { id: NEW_ID, name: "First" },
            { id: "44444444-4444-4444-4444-444444444444", name: "Second" },
        ]);

        const wrapper = mountPicker();
        await flushPromises();

        expect(wrapper.findAll("li").length).toBe(2);
        expect(wrapper.text()).toContain("workspacePicker.subtitle");
    });

    // ── PLAN-0614 M2 ─────────────────────────────────────────────────────────
    it("T3.5-①: 无工作区时渲染空态引导，点击打开创建对话框", async () => {
        mocks.listWorkspaces.mockResolvedValue([]);

        const wrapper = mountPicker();
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-picker-empty"]').exists()).toBe(true);
        const createButton = wrapper.get('[data-testid="workspace-picker-create"]');
        expect(createButton.text()).toBe("workspacePicker.createFirst");
        expect(wrapper.get('[data-testid="create-dialog-stub"]').attributes("data-open")).toBe(
            "false",
        );

        await createButton.trigger("click");

        expect(wrapper.get('[data-testid="create-dialog-stub"]').attributes("data-open")).toBe(
            "true",
        );
    });

    it("T3.5-③: 空态创建成功后刷新列表并进入新工作区", async () => {
        mocks.listWorkspaces
            .mockResolvedValueOnce([])
            .mockResolvedValueOnce([
                { id: NEW_ID, name: "My First Workspace", workspaceRole: "OWNER" },
            ]);

        const wrapper = mountPicker();
        await flushPromises();

        wrapper.getComponent(CreateDialogStub).vm.$emit("created", NEW_ID);
        await flushPromises();

        // 列表被重新拉取（第二次），并写入了 tab 上下文且导航到新工作区。
        expect(mocks.listWorkspaces).toHaveBeenCalledTimes(2);
        expect(mocks.writeTabWorkspace).toHaveBeenCalledWith(
            expect.objectContaining({ id: NEW_ID, name: "My First Workspace" }),
        );
        // 选中工作区落到工作区根页；根页属于工作区层级，展示会话索引。
        expect(mocks.push).toHaveBeenCalledWith(`/workbench/${NEW_ID}`);
    });
    // ── task-169 / F-02：列表页三件套（新建入口 / 搜索 / 空态出口）─────────────
    it("F-02: 有工作区时 header 也提供「新建工作区」入口；单工作区不显示搜索", async () => {
        mocks.listWorkspaces.mockResolvedValue([
            { id: "11111111-1111-1111-1111-111111111111", name: "Only one" },
        ]);

        const wrapper = mountPicker();
        await flushPromises();

        const headerCreate = wrapper.get('[data-testid="workspace-picker-new"]');
        expect(headerCreate.text()).toBe("workspacePicker.create");
        await headerCreate.trigger("click");
        expect(wrapper.get('[data-testid="create-dialog-stub"]').attributes("data-open")).toBe(
            "true",
        );
        // 只有一个工作区时不需要搜索面。
        expect(wrapper.find('[data-testid="workspace-picker-search"]').exists()).toBe(false);
    });

    it("F-02: 多工作区时按名称或 ID 过滤列表", async () => {
        mocks.listWorkspaces.mockResolvedValue([
            { id: "11111111-1111-1111-1111-111111111111", name: "Alpha" },
            { id: "44444444-4444-4444-4444-444444444444", name: "Beta" },
        ]);

        const wrapper = mountPicker();
        await flushPromises();
        expect(wrapper.findAll("li").length).toBe(2);

        const search = wrapper.get('[data-testid="workspace-picker-search"]');
        await search.setValue("beta");
        expect(wrapper.findAll("li").length).toBe(1);
        expect(
            wrapper
                .find('[data-testid="workspace-picker-item-44444444-4444-4444-4444-444444444444"]')
                .exists(),
        ).toBe(true);
        expect(
            wrapper
                .find('[data-testid="workspace-picker-item-11111111-1111-1111-1111-111111111111"]')
                .exists(),
        ).toBe(false);

        // ID 子串同样能命中（用户可以从日志/URL 里抄 ID 来搜）。
        await search.setValue("11111111");
        expect(wrapper.findAll("li").length).toBe(1);
        expect(
            wrapper
                .find('[data-testid="workspace-picker-item-11111111-1111-1111-1111-111111111111"]')
                .exists(),
        ).toBe(true);
    });

    it("F-02: 搜索无命中给「无匹配」文案与清除搜索出口", async () => {
        mocks.listWorkspaces.mockResolvedValue([
            { id: "11111111-1111-1111-1111-111111111111", name: "Alpha" },
            { id: "44444444-4444-4444-4444-444444444444", name: "Beta" },
        ]);

        const wrapper = mountPicker();
        await flushPromises();
        const search = wrapper.get('[data-testid="workspace-picker-search"]');
        await search.setValue("zzz-not-there");

        expect(wrapper.findAll("li").length).toBe(0);
        const empty = wrapper.get('[data-testid="workspace-picker-search-empty"]');
        expect(empty.text()).toContain("workspacePicker.searchEmpty");
        // 空结果 ≠ 没有工作区：出口是清除搜索，不是再点「新建」。
        await wrapper.get('[data-testid="workspace-picker-clear-search"]').trigger("click");
        expect(wrapper.findAll("li").length).toBe(2);
        expect(wrapper.find('[data-testid="workspace-picker-search-empty"]').exists()).toBe(false);
    });
    // ── task-38：工作台详情页（用户 2026-11-20 11:32 裁定）────────────────────────
    it("task-38: 页头用工作台文案，主操作给「新建会话」并复用独立会话对话框", async () => {
        mocks.listWorkspaces.mockResolvedValue([{ id: NEW_ID, name: "Only one" }]);

        const wrapper = mountPicker();
        await flushPromises();

        expect(wrapper.text()).toContain("workspacePicker.workbenchTitle");
        const newSession = wrapper.get('[data-testid="workspace-picker-new-session"]');
        expect(newSession.text()).toBe("workspacePicker.newSession");
        // 与「新建工作区」并列，两枚都在主操作区里（不是散落各处）。
        expect(
            wrapper
                .get('[data-testid="workspace-picker-actions"]')
                .find('[data-testid="workspace-picker-new-session"]')
                .exists(),
        ).toBe(true);
        expect(wrapper.get('[data-testid="standalone-dialog-stub"]').attributes("data-show")).toBe(
            "false",
        );

        await newSession.trigger("click");
        expect(wrapper.get('[data-testid="standalone-dialog-stub"]').attributes("data-show")).toBe(
            "true",
        );

        // 建成 → 关对话框并进入该会话；路径由 routes.ts 唯一决定（task-33 改名时本用例不该跟着红）。
        wrapper.getComponent(StandaloneDialogStub).vm.$emit("created", "sess-1");
        await flushPromises();
        expect(mocks.push).toHaveBeenCalledWith(standaloneChatPath("sess-1"));
        expect(wrapper.get('[data-testid="standalone-dialog-stub"]').attributes("data-show")).toBe(
            "false",
        );
    });

    // ── task-1132：P2 批 A（F1 / A-02）──────────────────────────────────────
    it("F1: 工作台容器内同名 CTA 唯一；页头入口叫「新建独立会话」以区别于工作区内新建", async () => {
        mocks.listWorkspaces.mockResolvedValue([{ id: NEW_ID, name: "Only one" }]);

        const wrapper = mountPicker();
        await flushPromises();

        const picker = wrapper.get('[data-testid="workspace-picker"]');
        const labels = picker
            .findAll("button")
            .map((button) => button.text())
            .filter((text) => text.length > 0);
        expect(new Set(labels).size, `重复 CTA：${labels.join(" | ")}`).toBe(labels.length);

        // 真实中文文案：页头是「新建独立会话」，与左栏「新建会话」（在工作区内建）不是同一个动作。
        const zh = (await import("../../i18n/messages/workspacePicker")).messages["zh-Hans"];
        const sidebarZh = (await import("../../i18n/messages/sidebar")).messages["zh-Hans"];
        expect(zh.workspacePicker.newSession).toBe("新建独立会话");
        expect(zh.workspacePicker.newSession).not.toBe(sidebarZh.sidebar.newChat);
    });

    it("A-02: 工作区卡显示名称 + 8 位短码与中文角色，完整 UUID 只在详情里", async () => {
        mocks.listWorkspaces.mockResolvedValue([
            { id: NEW_ID, name: "同名工作区", workspaceRole: "OWNER" },
        ]);

        const wrapper = mountPicker();
        await flushPromises();

        const card = wrapper.get(`[data-testid="workspace-picker-item-${NEW_ID}"]`);
        // 卡面本身不得出现 36 位 UUID（技术标识折叠）；角色不得再是 wire 值 OWNER。
        expect(card.text()).not.toContain(NEW_ID);
        expect(card.text()).toContain("workspacePicker.roleOwner");
        expect(card.text()).not.toMatch(/\bOWNER\b/);
        // task-1533：短码口径统一后，断言引用 `shortId()` 本身，不再写死十六进制前 8 位。
        // 短码走 i18n 插值（本 spec 的 t 会把参数序列化出来）。
        expect(card.text()).toContain(shortId(NEW_ID));

        const detail = wrapper.get(`[data-testid="workspace-picker-id-${NEW_ID}"]`);
        expect(detail.text()).toContain(NEW_ID);
    });

    it("task-38: 最近独立会话过滤已归档、按更新时间降序、最多 5 条，点击可进入", async () => {
        mocks.listWorkspaces.mockResolvedValue([{ id: NEW_ID, name: "Only one" }]);
        mocks.getWorkspacelessSessions.mockResolvedValue({
            sessions: [
                { id: "s-old", title: "Oldest", updatedAt: "2026-11-01T00:00:00Z" },
                { id: "s-new", title: "Newest", updatedAt: "2026-11-20T00:00:00Z" },
                { id: "s-mid", title: "Middle", updatedAt: "2026-11-10T00:00:00Z" },
                {
                    id: "s-archived",
                    title: "Archived",
                    updatedAt: "2026-11-19T00:00:00Z",
                    archived: true,
                },
                { id: "s-a", title: "", updatedAt: "2026-11-05T00:00:00Z" },
                { id: "s-b", title: "B", updatedAt: "2026-11-04T00:00:00Z" },
                { id: "s-c", title: "C", updatedAt: "2026-11-03T00:00:00Z" },
            ],
        });

        const wrapper = mountPicker();
        await flushPromises();

        const block = wrapper.get('[data-testid="workspace-picker-standalone"]');
        const ids = block
            .findAll('[data-testid^="workspace-picker-standalone-item-"]')
            .map((item) =>
                item.attributes("data-testid")!.replace("workspace-picker-standalone-item-", ""),
            );
        // 降序前 5：s-new / s-mid / s-a / s-b / s-c（s-archived 被过滤、s-old 被上限截掉）。
        expect(ids).toEqual(["s-new", "s-mid", "s-a", "s-b", "s-c"]);
        // 没有标题的会话回落显示 id，不留空按钮。
        expect(
            wrapper.get('[data-testid="workspace-picker-standalone-item-s-a"]').text(),
        ).toContain("s-a");

        await wrapper
            .get('[data-testid="workspace-picker-standalone-item-s-new"]')
            .trigger("click");
        await flushPromises();
        expect(mocks.push).toHaveBeenCalledWith(standaloneChatPath("s-new"));
    });

    it("task-38: 没有独立会话时整块不渲染（不占位、不留空标题）", async () => {
        mocks.listWorkspaces.mockResolvedValue([{ id: NEW_ID, name: "Only one" }]);
        mocks.getWorkspacelessSessions.mockResolvedValue({ sessions: [] });

        const wrapper = mountPicker();
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-picker-standalone"]').exists()).toBe(false);
        // 反向对照：工作区列表照常渲染 —— 索引块缺席不该影响主路径。
        expect(wrapper.find(`[data-testid="workspace-picker-item-${NEW_ID}"]`).exists()).toBe(true);
    });

    it("task-38: 独立会话请求失败时整块消失，但工作区列表不受影响", async () => {
        mocks.listWorkspaces.mockResolvedValue([{ id: NEW_ID, name: "Only one" }]);
        mocks.getWorkspacelessSessions.mockRejectedValue(new Error("boom"));

        const wrapper = mountPicker();
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-picker-standalone"]').exists()).toBe(false);
        expect(wrapper.find(`[data-testid="workspace-picker-item-${NEW_ID}"]`).exists()).toBe(true);
        // 失败不升级成页面级错误条：错误面只在工作区加载失败时出现。
        expect(wrapper.find('[role="alert"]').exists()).toBe(false);
    });

    it("workspace load failure: localized primary copy, never raw backend detail", async () => {
        mocks.listWorkspaces.mockRejectedValue({
            problem: { code: "WORKSPACE_BUSY", detail: "raw backend detail" },
        });

        const wrapper = mountPicker();
        await flushPromises();

        const alert = wrapper.get('[role="alert"]');
        // WORKSPACE_BUSY has dedicated localized copy from mappedErrorCopy.
        expect(alert.text()).toContain("工作区繁忙");
        expect(alert.text()).not.toContain("raw backend detail");
    });

    it("全局导航从 GLOBAL_MODULES 单一投影，并保留 44px 命中区", async () => {
        mocks.listWorkspaces.mockResolvedValue([]);

        const wrapper = mountPicker();
        await flushPromises();

        const links = wrapper.get('[data-testid="workspace-picker-links"]');
        const expected = [
            ["calendar", "/calendar"],
            ["notifications", "/notifications"],
            ["scheduled-tasks", "/scheduled-tasks"],
            ["org-members", "/members"],
            ["resources", "/resources"],
            ["settings", "/settings"],
        ] as const;
        for (const [id, href] of expected) {
            const link = links.get(`[data-testid="workspace-picker-link-${id}"]`);
            expect(link.attributes("href")).toBe(href);
            expect(link.classes()).toContain("min-h-11");
        }
        expect(links.findAll("a")).toHaveLength(expected.length);

        await links.get('[data-testid="workspace-picker-link-settings"]').trigger("click");
        expect(mocks.push).toHaveBeenCalledWith("/settings");
        await links.get('[data-testid="workspace-picker-link-calendar"]').trigger("click");
        expect(mocks.push).toHaveBeenCalledWith("/calendar");
        await links.get('[data-testid="workspace-picker-link-notifications"]').trigger("click");
        expect(mocks.push).toHaveBeenCalledWith("/notifications");
        await links.get('[data-testid="workspace-picker-link-scheduled-tasks"]').trigger("click");
        expect(mocks.push).toHaveBeenCalledWith("/scheduled-tasks");
    });

    /**
     * task-147 / `DSD-1514`：左栏「添加工作区」改为就地开全局对话框后，`?create=1` **仍然是
     * 可用深链** —— 它的落点场景是「没有工作区上下文、停在 /workbench 选择面」：守卫不重定向，
     * 选择面就是那一跳的消费者。这条用例钉住「拆掉左栏那条路由跳转，不等于把深链一起废了」。
     */
    it("task-147: ?create=1 深链在选择面仍能打开创建对话框并抹掉参数", async () => {
        mocks.listWorkspaces.mockResolvedValue([]);
        mocks.routeQuery.create = "1";

        const wrapper = mountPicker();
        await flushPromises();

        expect(wrapper.get('[data-testid="create-dialog-stub"]').attributes("data-open")).toBe(
            "true",
        );
        // 参数只消费一次：打开后立刻 replace 抹掉，避免刷新/回退再弹一次。
        const lastCall = mocks.replace.mock.calls[mocks.replace.mock.calls.length - 1]?.[0] as {
            query: Record<string, unknown>;
        };
        expect(lastCall.query.create).toBeUndefined();
    });
});
