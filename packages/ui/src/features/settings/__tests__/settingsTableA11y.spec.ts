import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { createMemoryHistory, createRouter } from "vue-router";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import { api } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import RolesView from "../../../views/settings/RolesView.vue";

/**
 * task-1016 —— 设置区表格行操作按钮的**可访问名称**抽象断言。
 *
 * <p>事故（task-940 走查 / settings 预设表）：每行「操作」列的编辑按钮只有
 * `<Pencil aria-hidden>`，既无 `aria-label` 也无 `title` ⇒ AX 树里是 12 个无名「按钮」；
 * 删除按钮只有 `disabled` + `title`。这类缺陷人眼看不出来，必须由断言兜住。</p>
 *
 * <p>**为什么是两层，而不是只写一个 mount 测试**：
 * ① 运行时 AX 断言只能覆盖「有行数据」的表格 —— 空表根本渲染不出按钮，
 *    「所有 button 都有名字」会变成空真（0 个对象）。
 * ② 设置区表格分布在 `views/settings` 与 `components/settings` 两处、共 8 个文件，
 *    其中多数需要重夹具（主体/凭据/会话面板）。给每个都造行夹具的代价高于收益，
 *    而缺陷类别是**纯模板形态**（图标按钮没声明名称）。
 * ⇒ 运行时断言锁「真实渲染结果」（RolesView，含系统行 + 自定义行），
 *    静态规则锁「全量覆盖面」（动态发现，新增表格文件自动进入扫描面，不锁文件数/行数）。</p>
 */

const SETTINGS_TABLE_SOURCES = {
    ...import.meta.glob("../../../views/settings/**/*.vue", {
        query: "?raw",
        import: "default",
        eager: true,
    }),
    ...import.meta.glob("../../../components/settings/**/*.vue", {
        query: "?raw",
        import: "default",
        eager: true,
    }),
} as Record<string, string>;

/** 表格区域（非贪婪；设置区没有嵌套表格）。 */
function tableRegions(source: string): string[] {
    return [...source.matchAll(/<table\b[\s\S]*?<\/table>/g)].map((match) => match[0]);
}

type Control = { tag: string; attrs: string; inner: string };

/** 表格里可点击控件的「开标签属性 + 内部内容」；自闭合控件 inner 为空。 */
function controlsIn(region: string): Control[] {
    const controls: Control[] = [];
    for (const tag of ["Button", "button"]) {
        const pattern = new RegExp(`<${tag}\\b([^>]*?)(?:/>|>([\\s\\S]*?)</${tag}>)`, "g");
        for (const match of region.matchAll(pattern)) {
            controls.push({ tag, attrs: match[1] ?? "", inner: match[2] ?? "" });
        }
    }
    return controls;
}

const NAME_ATTR = /\b(?:aria-label|aria-labelledby|title)\b/;

/** 内部是否有可见文本：模板插值（`{{ … }}`）在渲染期产出文本，算有名称。 */
function hasInnerText(inner: string): boolean {
    if (inner.includes("{{")) return true;
    return inner.replace(/<[^>]*>/g, " ").trim().length > 0;
}

function iconOnlyWithoutName(control: Control): boolean {
    return !NAME_ATTR.test(control.attrs) && !hasInnerText(control.inner);
}

/** 运行时可访问名：aria-label 优先，其次 aria-labelledby 指向的文本，最后内容文本/title。 */
function accessibleName(element: Element): string {
    const ariaLabel = element.getAttribute("aria-label");
    if (ariaLabel && ariaLabel.trim()) return ariaLabel.trim();
    const labelledBy = element.getAttribute("aria-labelledby");
    if (labelledBy) {
        const text = labelledBy
            .split(/\s+/)
            .map((id) => element.ownerDocument.getElementById(id)?.textContent ?? "")
            .join(" ")
            .trim();
        if (text) return text;
    }
    const text = (element.textContent ?? "").trim();
    if (text) return text;
    return (element.getAttribute("title") ?? "").trim();
}

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    const mocked = {
        presetsCatalog: vi.fn<typeof apiModule.api.presetsCatalog>(),
        listPresets: vi.fn<typeof apiModule.api.listPresets>(),
        createPreset: vi.fn<typeof apiModule.api.createPreset>(),
        updatePreset: vi.fn<typeof apiModule.api.updatePreset>(),
        deletePreset: vi.fn<typeof apiModule.api.deletePreset>(),
        getBindings: vi.fn<typeof apiModule.api.getBindings>(),
        replaceBindings: vi.fn<typeof apiModule.api.replaceBindings>(),
        comparePresetGovernance: vi.fn<typeof apiModule.api.comparePresetGovernance>(),
        realignPresetGovernance: vi.fn<typeof apiModule.api.realignPresetGovernance>(),
        listAdminUsers: vi.fn<typeof apiModule.api.listAdminUsers>(),
        listWorkspaces: vi.fn<typeof apiModule.api.listWorkspaces>(),
        getWorkspaceAgents: vi.fn<typeof apiModule.api.getWorkspaceAgents>(),
        listAgentPrincipals: vi.fn<typeof apiModule.api.listAgentPrincipals>(),
        getAgentRoles: vi.fn<typeof apiModule.api.getAgentRoles>(),
        bindAgentRole: vi.fn<typeof apiModule.api.bindAgentRole>(),
        unbindAgentRole: vi.fn<typeof apiModule.api.unbindAgentRole>(),
    };
    return { ...actual, api: { ...actual.api, ...mocked } };
});

const authState = vi.hoisted(() => ({
    isAdmin: true,
    canManageRoles: true,
    currentWorkspaceId: null as string | null,
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        ensureSelfPermissions: () => Promise.resolve(true),
        get isAdmin() {
            return authState.isAdmin;
        },
        get canManageRoles() {
            return authState.canManageRoles;
        },
        get currentWorkspaceId() {
            return authState.currentWorkspaceId;
        },
    }),
}));

const mockedApi = vi.mocked(api, true);

const ATOM: apiModule.ApiPresetAtom = {
    name: "read",
    scopeClass: "both",
    capability: false,
    resource: "*",
};

function preset(overrides: Partial<apiModule.ApiPreset> = {}): apiModule.ApiPreset {
    return {
        id: "role-1",
        name: "AUDITOR",
        displayName: "Auditor",
        description: null,
        system: false,
        atoms: [ATOM],
        bindingCount: 0,
        ...overrides,
    };
}

const SYSTEM_ROLE = preset({
    id: "role-sys",
    name: "SUPER_ADMIN",
    displayName: "Super admin",
    system: true,
    bindingCount: 2,
});
const CUSTOM_ROLE = preset();

function makeRouter() {
    return createRouter({
        history: createMemoryHistory(),
        routes: ["/settings/presets", "/settings/config-locks", "/settings/config"].map((path) => ({
            path,
            component: { template: "<div />" },
        })),
    });
}

let wrappers: VueWrapper[] = [];

async function mountRolesView() {
    const wrapper = mount(RolesView, {
        attachTo: document.body,
        global: { plugins: [i18n, makeRouter()] },
    });
    wrappers.push(wrapper);
    await flushPromises();
    await vi.waitFor(() => {
        expect(document.body.querySelector('[data-testid="roles-table"]')).toBeTruthy();
    });
    return wrapper;
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    authState.isAdmin = true;
    authState.canManageRoles = true;
    mockedApi.presetsCatalog.mockResolvedValue({
        atoms: [ATOM],
        scopes: ["instance", "workspace"],
    });
    mockedApi.listPresets.mockResolvedValue([SYSTEM_ROLE, CUSTOM_ROLE]);
    mockedApi.getBindings.mockResolvedValue({
        scopeType: "instance",
        scopeId: null,
        bindings: [],
    });
    mockedApi.listAdminUsers.mockResolvedValue([]);
    mockedApi.listWorkspaces.mockResolvedValue([]);
    mockedApi.getWorkspaceAgents.mockResolvedValue([]);
    mockedApi.listAgentPrincipals.mockResolvedValue([]);
    mockedApi.getAgentRoles.mockResolvedValue([]);
    mockedApi.comparePresetGovernance.mockResolvedValue({
        subjectType: "user",
        subjectId: "",
        scopes: [],
        summary: { missing: 0, extra: 0, localAdded: 0, overridden: 0, changed: false },
    });
});

afterEach(() => {
    wrappers.forEach((wrapper) => wrapper.unmount());
    wrappers = [];
    document.body.innerHTML = "";
});

describe("task-1016 · 设置区表格控件的可访问名称", () => {
    it("全量覆盖面：settings 下每个 <table> 里的图标按钮都必须声明名称", () => {
        const tableFiles = Object.entries(SETTINGS_TABLE_SOURCES)
            .filter(([, source]) => tableRegions(source).length > 0)
            .map(([file]) => file)
            .sort();

        // 对象数量 + 结果：扫不到表格文件 = 假绿。
        expect(
            tableFiles.length,
            `settings 下应能发现含 <table> 的组件，实际 ${tableFiles.length} 个`,
        ).toBeGreaterThan(0);

        const violations: string[] = [];
        let tables = 0;
        let controls = 0;
        let iconOnly = 0;
        for (const file of tableFiles) {
            for (const region of tableRegions(SETTINGS_TABLE_SOURCES[file] ?? "")) {
                tables += 1;
                for (const control of controlsIn(region)) {
                    controls += 1;
                    if (iconOnlyWithoutName(control)) {
                        iconOnly += 1;
                        violations.push(`${file} :: <${control.tag} ${control.attrs.trim()}>`);
                    }
                }
            }
        }

        // 同一份读数既进断言也进日志，证据里能核对「对象数量 + 结果」。
        console.log(
            `[a11y] settings tables=${tables} files=${tableFiles.length} controls=${controls} iconOnlyWithoutName=${iconOnly}`,
        );
        expect(tables).toBeGreaterThan(0);
        expect(controls).toBeGreaterThan(0);
        expect(violations, `表格里出现无名称的图标按钮：\n${violations.join("\n")}`).toEqual([]);
    });

    it("真实渲染（RolesView）：表格按钮都有非空可访问名，且系统行删除按钮不进 AX 树", async () => {
        const wrapper = await mountRolesView();
        const table = wrapper.get('[data-testid="roles-table"]');
        const buttons = table.findAll("button");

        // 两行（系统 + 自定义）⇒ 每行 2 个按钮，按真实渲染结果计数。
        expect(buttons.length, "预设表应渲染出行操作按钮").toBeGreaterThan(0);

        const hidden = buttons.filter((button) => button.attributes("aria-hidden") === "true");
        const exposed = buttons.filter((button) => button.attributes("aria-hidden") !== "true");
        const unnamed = exposed
            .map((button) => ({ name: accessibleName(button.element), html: button.html() }))
            .filter((entry) => entry.name.length === 0);

        console.log(
            `[a11y] RolesView tableButtons=${buttons.length} exposed=${exposed.length} ariaHidden=${hidden.length}`,
        );
        // AX 片段：逐按钮打「testid → 可访问名」，证据里可直接与修复前对照。
        console.log(
            "[a11y] AX " +
                exposed
                    .map(
                        (button) =>
                            `${button.attributes("data-testid") ?? "?"}="${accessibleName(button.element)}"`,
                    )
                    .join(" | "),
        );
        expect(exposed.length).toBeGreaterThan(0);
        expect(
            unnamed,
            `AX 树里出现无名按钮：\n${unnamed.map((entry) => entry.html).join("\n")}`,
        ).toEqual([]);

        // 要求 2：系统预设的「不可删除」不再作为可朗读/可聚焦按钮（行内说明留在 title + 系统徽标）。
        const systemDelete = wrapper.get('[data-testid="role-delete-SUPER_ADMIN"]');
        expect(systemDelete.attributes("disabled")).toBeDefined();
        expect(systemDelete.attributes("aria-hidden")).toBe("true");
        expect(systemDelete.attributes("tabindex")).toBe("-1");

        // 要求 1：名称带行上下文（预设显示名），不是干巴巴的「编辑」。
        expect(
            wrapper.get('[data-testid="role-edit-SUPER_ADMIN"]').attributes("aria-label"),
        ).toContain("Super admin");
        expect(
            wrapper.get('[data-testid="role-delete-AUDITOR"]').attributes("aria-label"),
        ).toContain("Auditor");
    });
});
