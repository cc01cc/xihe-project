import { describe, it, expect, beforeEach, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { setActivePinia, createPinia } from "pinia";
import { createI18n } from "vue-i18n";
import type { RouteLocationNormalizedLoaded } from "vue-router";
import { api, apiRaw } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import ImportPreview from "../../../components/settings/ImportPreview.vue";

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<() => void>(),
        replace: vi.fn<() => void>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    useRoute: () =>
        ({
            name: "settings-data",
            path: "/settings/data",
            params: {},
            query: {},
            hash: "",
            fullPath: "/settings/data",
            matched: [],
            redirectedFrom: undefined,
            meta: {},
        }) as RouteLocationNormalizedLoaded,
    useRouter: () => ({
        push: vi.fn<(location: unknown) => Promise<void>>(),
        replace: vi.fn<(location: unknown) => Promise<void>>(),
    }),
    RouterLink: { template: "<a><slot /></a>" },
}));

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getSelfPermissions: vi.fn<typeof apiModule.api.getSelfPermissions>(),
        },
        apiRaw: vi.fn<typeof apiModule.apiRaw>(),
    };
});

const messages = {
    "zh-CN": {
        // 错误面统一入口的兜底文案。本 fixture 是 errors.* 的**子集副本**，
        // 作用是让本组件的分支在离线夹具下可判；字面**手工随真值同步**（下面 unknownCode 是
        // 「展开技术详情」那版），但**同步不受任何保证** —— 真值以 src/i18n/index.ts 为准，
        // 等值性不由本文件保证。这里不并列写「同值」，也不改成「等值断言」：前者是假陈述，
        // 后者等于把局部夹具钉成全仓契约；check:i18n-fixture-copies 比的是引用关系，不会提醒。
        errors: {
            requestFailed: "请求失败，请稍后重试；若多次失败请联系管理员。",
            unknownCode:
                "请求失败，请稍后重试；若持续失败，请展开「技术详情」，把其中的错误码报给管理员。",
            technicalDetail: "技术详情",
        },
        settings: {
            dataControls: "数据控制",
            exportSettings: "导出设置",
            exportChats: "导出会话",
            // 该按钮已停用，说明文案常显（值随真源手工同步，等值性不由本文件保证）。
            exportChatsUnavailable:
                "批量会话导出暂未实现；需要导出单个会话时，在会话输入框里发送 {command} 命令（下载 Markdown 文件）。",
            import: "导入",
            knowledge: "知识库",
            // 权限面文案（无 atom 信息条 / atom 缺失 403 卡片）。
            ia: {
                noAtomTitle: "本页没有权限原子：",
                noAtomBody: "内容按你的归属自动收窄，这里不会出现 403。",
                atomDeniedTitle: "权限不足",
                atomDeniedBody: "缺少「{atom}」权限（{code}）。这是授权问题，不是功能缺失。",
                atomDeniedNotGap: "本页不是后端缺口。",
                // 按动作分判的两条就地说明。
                instanceWriteAtomNeeded: "导入需要 {atom} 原子。",
                instanceExportCapabilityNeeded: "导出需要能力位 {capability}。",
            },
            permissionAtom: {
                credentialManage: "凭据管理",
                createOwnAgent: "创建个人智能体",
                writeInstanceContent: "写入实例内容",
            },
            // ImportPreview 的文案：本地词典只补它挂载时真正读到的键，避免 stderr 噪声。
            importPreview: "导入预览",
            importFile: "文件",
            importSize: "大小",
            importChats: "会话数",
            importMessages: "消息数",
        },
        common: {
            confirm: "确认",
            loading: "加载中...",
            retry: "重试",
            cancel: "取消",
            close: "关闭",
        },
    },
};

function createI18nInstance() {
    return createI18n({ legacy: false, locale: "zh-CN", fallbackLocale: "zh-CN", messages });
}

/**
 * 能力位来自 `/auth/me` 缓存的 `user.capabilities`（`stores/auth.ts:68-70`）。
 * 本文件的 auth 是真 store（只 mock api），所以能力位要用 localStorage 种子控制 —— 且必须在
 * store 实例化（组件 mount）之前种下。
 */
function seedCapability(isInstanceAdmin: boolean) {
    localStorage.setItem(
        "xihe-user",
        JSON.stringify({
            id: "user-1",
            email: "user@example.com",
            name: "User",
            capabilities: { isInstanceAdmin, isInstanceSuper: false, workspaceAdminOf: [] },
        }),
    );
}

/**
 * 抓下载。`downloadBlob` 的可见效果是「造一个 `<a download=…>` 并点它」，所以判据落在
 * **被创建的 anchor 的 download 属性**上（这比 spy 组件内部函数更贴近用户看到的结果：到底有没有
 * 文件名落盘）。
 *
 * 注意：**在模块作用域一次性安装 spy**，不在每个用例里重装 —— 重装时 `document.createElement`
 * 已经是上一次 spy 的代理，`bind` 到它会让代理递归调用自己（`RangeError: Maximum call stack size
 * exceeded`，本文件实测过）。`downloadAnchors` 由用例自己清空。
 */
const downloadAnchors: HTMLAnchorElement[] = [];
const realCreateElement = document.createElement.bind(document);
vi.spyOn(document, "createElement").mockImplementation(((tag: string, options?: any) => {
    const element = realCreateElement(tag, options);
    if (tag === "a") downloadAnchors.push(element as HTMLAnchorElement);
    return element;
}) as typeof document.createElement);

/** 数据面按实例原子门控；默认「已授予」，denied 用例显式收回。 */
function selfPermissions(atoms: string[]) {
    return {
        userId: "user-1",
        instanceCapabilities: [] as string[],
        instancePermissions: atoms.map((actionClass) => ({ actionClass, resource: "*" })),
        workspaces: [],
    };
}

beforeEach(() => {
    vi.clearAllMocks();
    localStorage.clear();
    sessionStorage.clear();
    setActivePinia(createPinia());
    // auth store 的 token 来自 localStorage；无 token ⇒ ensureSelfPermissions() fail-closed。
    localStorage.setItem("xihe-token", "test-token");
    vi.mocked(api, true).getSelfPermissions.mockResolvedValue(
        selfPermissions(["WRITE_INSTANCE_CONTENT"]) as never,
    );
    globalThis.URL.createObjectURL = vi.fn<() => string>(() => "blob:mock");
    globalThis.URL.revokeObjectURL = vi.fn<(url: string) => void>(() => undefined);
    vi.mocked(apiRaw).mockReset();
});

describe("DataControlsView", () => {
    it("renders title", async () => {
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();
        expect(wrapper.text()).toContain("数据控制");
    });

    it("renders export settings button", async () => {
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();
        expect(wrapper.text()).toContain("导出设置");
    });

    /**
     * **CP 没有批量会话导出能力**（实例层只有 `GET /api/v1/config/export`；会话只有单会话
     * Markdown `GET /api/v1/sessions/{id}/export?branchId=`；`ExportService.exportChats` 是未接线孤儿）
     * ⇒ 原按钮点下去会「成功下载」一份配置 JSON 并命名成 `xihe-chats.json`：可点、无报错、内容是错的。
     * 这里锁住替代形态：按钮**停用**且**常显**当前可执行的指路（不写「即将支持」这类未来态）。
     */
    it("the chats export button is disabled and states what works today", async () => {
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();

        const button = wrapper.get('[data-testid="settings-data-export-chats"]');
        expect(button.text()).toContain("导出会话");
        expect(button.attributes("disabled")).toBeDefined();
        // 说明必须是**在屏**的段落（不是 title/tooltip：键盘与读屏都读不到后者），
        // 且点名唯一可用的替代路径（会话内 `/export` 命令）。
        const note = wrapper.get('[data-testid="settings-data-export-chats-unavailable"]');
        expect(note.text()).toBe(
            messages["zh-CN"].settings.exportChatsUnavailable.replace("{command}", "/export"),
        );
        // 与「缺能力位」说明是两回事：那条讲授权，这条讲能力缺口，不许合并成一条。
        expect(note.text()).not.toContain("cap:instance:admin");
    });

    /**
     * 「导出会话」的行为判据（Lead 裁定 ②）：断言**请求与下载**，不是「按钮有 disabled 属性」。
     * (a) 点「导出会话」⇒ 一个 `/config/export` 请求都不发、也不产生任何下载；
     * (b) 点「导出设置」⇒ 恰好一次 `/config/export`，且落盘文件名仍是 `xihe-settings.json`
     *     —— 别把唯一能用的那个一起弄坏。
     */
    it("clicking chats requests nothing and creates no download", async () => {
        seedCapability(true);
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();

        downloadAnchors.length = 0;
        vi.mocked(apiRaw).mockClear();
        await wrapper.get('[data-testid="settings-data-export-chats"]').trigger("click");
        await flushPromises();

        expect(vi.mocked(apiRaw)).not.toHaveBeenCalled();
        expect(downloadAnchors.map((anchor) => anchor.download)).toEqual([]);
    });

    it("export settings still requests /config/export once and keeps its filename", async () => {
        seedCapability(true);
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();

        vi.mocked(apiRaw).mockResolvedValue({
            blob: () => Promise.resolve(new Blob(["{}"], { type: "application/json" })),
        } as unknown as Response);
        downloadAnchors.length = 0;
        vi.mocked(apiRaw).mockClear();
        await wrapper.get('[data-testid="settings-data-export-settings"]').trigger("click");
        await flushPromises();

        expect(vi.mocked(apiRaw)).toHaveBeenCalledTimes(1);
        expect(vi.mocked(apiRaw)).toHaveBeenCalledWith("/config/export");
        expect(downloadAnchors.map((anchor) => anchor.download)).toEqual(["xihe-settings.json"]);
    });

    it("renders import button", async () => {
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();
        expect(wrapper.text()).toContain("导入");
    });

    it("opens ImportPreview on file selection", async () => {
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();
        const fileInput = wrapper.find('input[type="file"]');
        expect(fileInput.exists()).toBe(true);
    });

    // 数据面是**有 atom**的页 —— 没被授予时给 403 视图，并且**不取数**（判据②）。
    it("renders the 403 view and skips all requests when WRITE_INSTANCE_CONTENT is missing", async () => {
        vi.mocked(api, true).getSelfPermissions.mockResolvedValue(selfPermissions([]) as never);
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();

        expect(wrapper.find('[data-testid="settings-atom-denied"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("WRITE_INSTANCE_CONTENT");
        // 中文权限名与机器码同时在屏
        expect(wrapper.text()).toContain("写入实例内容");
        // 实例数据主体不挂载：导出 / 导入按钮不在 DOM（403 只守实例数据面）。
        expect(wrapper.text()).not.toContain("导出设置");
    });

    // **按动作分判** —— import 门 = 写原子；export 门 = 能力位。
    it("disables only the import button when WRITE_INSTANCE_CONTENT is missing but the capability is held", async () => {
        seedCapability(true);
        vi.mocked(api, true).getSelfPermissions.mockResolvedValue(selfPermissions([]) as never);
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();

        // 页面不再整页 403：导出那一半 CP 仍然放行（cap:instance:admin）。
        expect(wrapper.find('[data-testid="settings-atom-denied"]').exists()).toBe(false);
        const importButton = wrapper.get('[data-testid="settings-data-import"]');
        expect(importButton.attributes("disabled")).toBeDefined();
        // 就地说明（不是 `title` 提示）：键盘与读屏都能读到，且点名机器码。
        expect(wrapper.get('[data-testid="settings-data-import-denied"]').text()).toContain(
            "WRITE_INSTANCE_CONTENT",
        );
        expect(
            wrapper.get('[data-testid="settings-data-export-settings"]').attributes("disabled"),
        ).toBeUndefined();
    });

    it("disables only the export buttons when the capability is missing but the write atom is held", async () => {
        seedCapability(false);
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();

        expect(wrapper.find('[data-testid="settings-atom-denied"]').exists()).toBe(false);
        const exportButton = wrapper.get('[data-testid="settings-data-export-settings"]');
        expect(exportButton.attributes("disabled")).toBeDefined();
        expect(wrapper.get('[data-testid="settings-data-export-denied"]').text()).toContain(
            "cap:instance:admin",
        );
        expect(
            wrapper.get('[data-testid="settings-data-import"]').attributes("disabled"),
        ).toBeUndefined();
    });

    it("renders the data controls when the atom is granted", async () => {
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();

        expect(wrapper.find('[data-testid="settings-atom-denied"]').exists()).toBe(false);
        expect(wrapper.text()).toContain("导出设置");
    });

    it("does not mount its own settings nav; the layout owns navigation", async () => {
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();
        expect(wrapper.find('[data-testid^="settings-nav-"]').exists()).toBe(false);
    });
});

/**
 * M1 页面替换丢面：旧 `ConfigSettings.vue` 把导入报告的 `warnings[]` 渲染成
 * `[data-testid="config-import-warnings"]` 列表，新 `/settings/data` 页只留了
 * `Imported: x, Skipped: y`，CP 的降级/跳过说明（如
 * `provider-connections: 1 credential(s) skipped - rebuild them via …`）被静默丢弃。
 * 这里锁三件事：有 warnings 渲染 N 条、无 warnings **不渲染空容器**、形状异常时只留字符串。
 */
describe("DataControlsView import warnings", () => {
    function importResponse(payload: unknown): Response {
        return { json: () => Promise.resolve(payload) } as unknown as Response;
    }

    async function mountView() {
        const { default: DataControlsView } = await import("../DataControlsView.vue"),
            wrapper = mount(DataControlsView, { global: { plugins: [createI18nInstance()] } });
        await flushPromises();
        return wrapper;
    }

    /** 走用户路径：选文件 ⇒ 预览挂载 ⇒ 确认导入。 */
    async function confirmImport(wrapper: VueWrapper, payload: unknown) {
        vi.mocked(apiRaw).mockResolvedValue(importResponse(payload));
        const file = new File([JSON.stringify({ chats: [] })], "settings.json", {
                type: "application/json",
            }),
            input = wrapper.find('input[type="file"]');
        Object.defineProperty(input.element, "files", { value: [file], configurable: true });
        await input.trigger("change");
        await flushPromises();
        const preview = wrapper.findComponent(ImportPreview);
        expect(preview.exists()).toBe(true);
        preview.vm.$emit("confirm", { file, chatCount: 0, messageCount: 0 });
        await flushPromises();
        expect(vi.mocked(apiRaw)).toHaveBeenCalledWith("/config/import", expect.anything());
    }

    it("renders every CP warning line after a successful import", async () => {
        const wrapper = await mountView();
        await confirmImport(wrapper, {
            imported: 3,
            skipped: 1,
            warnings: [
                "provider-connections: 1 credential(s) skipped - rebuild them via the credentials page",
                "tool-faces: 2 entries ignored (unknown category)",
            ],
        });

        const list = wrapper.find('[data-testid="config-import-warnings"]');
        expect(list.exists()).toBe(true);
        expect(list.findAll("li")).toHaveLength(2);
        expect(list.text()).toContain("provider-connections: 1 credential(s) skipped");
        expect(list.text()).toContain("tool-faces: 2 entries ignored");
        expect(wrapper.text()).toContain("Imported: 3, Skipped: 1");
    });

    it("renders no warnings container at all when CP reports none", async () => {
        const wrapper = await mountView();
        await confirmImport(wrapper, { imported: 1, skipped: 0 });

        expect(wrapper.find('[data-testid="config-import-warnings"]').exists()).toBe(false);
        expect(wrapper.text()).toContain("Imported: 1, Skipped: 0");
    });

    it("keeps only non-empty strings when the warnings shape is unexpected", async () => {
        const wrapper = await mountView();
        await confirmImport(wrapper, {
            imported: 2,
            skipped: 0,
            warnings: [null, "   ", { detail: "nope" }, "only-this-one"],
        });

        const list = wrapper.find('[data-testid="config-import-warnings"]');
        expect(list.exists()).toBe(true);
        expect(list.findAll("li")).toHaveLength(1);
        expect(list.text()).toBe("only-this-one");
    });
});
