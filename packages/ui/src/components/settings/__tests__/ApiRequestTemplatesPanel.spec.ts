/**
 * 本文件测的组件是 **`../ContextTemplatesPanel.vue`**（不是同名的 ApiRequestTemplatesPanel.vue ——
 * 那个文件不存在）。命名漂移是历史遗留：域键叫 `model-config`，组件后来改名为
 * ContextTemplatesPanel。**改该组件的人请 grep 组件名而不是文件名**，否则会误判「没有单测」。
 * （runtime-1 在 task-409 复核时照出；重命名文件会动 import 路径，另批再做。）
 */
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import Panel from "../ContextTemplatesPanel.vue";

// jsdom 没有布局引擎：reka 的 listbox 开层时会对选项调 scrollIntoView。只在本文件替换并还原。
const originalScrollIntoView = Element.prototype.scrollIntoView;

beforeAll(() => {
    Element.prototype.scrollIntoView = vi.fn<(argCount?: number) => void>();
});

afterAll(() => {
    Element.prototype.scrollIntoView = originalScrollIntoView;
});
import { listApiInputTypes } from "../../../services/providerConnectionService";
import { readTemplateConfig, validateTemplate } from "../../../services/apiRequestTemplates";
import { jsonDocText, jsonEditorView, setJsonDoc } from "./jsonEditorAsserts";
import type * as apiRequestTemplatesModule from "../../../services/apiRequestTemplates";
import { openSelect, setSelectValue } from "../../../test-utils/select";
import { SelectItem } from "../../ui/select";

vi.mock("../../../services/providerConnectionService", () => ({
    listApiInputTypes: vi.fn<typeof listApiInputTypes>(),
}));
vi.mock("../../../services/apiRequestTemplates", async (importOriginal) => ({
    ...(await importOriginal<typeof apiRequestTemplatesModule>()),
    readTemplateConfig: vi.fn<typeof readTemplateConfig>(),
    validateTemplate: vi.fn<typeof validateTemplate>(),
}));
vi.mock("vue-sonner", () => ({
    toast: {
        info: vi.fn<(message: string) => void>(),
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
    },
}));
vi.mock("vue-i18n", async (importOriginal) => ({
    ...(await importOriginal<Record<string, unknown>>()),
    useI18n: () => ({ t: (key: string) => key }),
}));
const builtin = {
    id: "builtin",
    version: 1,
    name: "Builtin",
    apiTypeId: "openai-chat-completions",
    apiTypeVersion: 1,
    bodySource: '{"model":"${xh.model}","messages":[{"role":"user","content":"${xh.user_input}"}]}',
    status: "published",
};

beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(listApiInputTypes).mockResolvedValue({
        types: [{ apiTypeId: builtin.apiTypeId, version: 1, operation: "chat" }],
    } as Awaited<ReturnType<typeof listApiInputTypes>>);
    vi.mocked(readTemplateConfig).mockResolvedValue({ templates: JSON.stringify([builtin]) });
    vi.mocked(validateTemplate).mockResolvedValue({ valid: true, diagnostics: [] });
});

async function createDraft(wrapper: VueWrapper) {
    await wrapper.get('[data-testid="api-request-new"]').trigger("click");
    await flushPromises();
    await setSelectValue(
        wrapper,
        '[data-testid="api-request-draft-type"]',
        `${builtin.apiTypeId}@1`,
    );
    await flushPromises();
}

describe("API request template lifecycle", () => {
    it("clears the previous scope selection and ignores its late publication", async () => {
        let finish!: (value: { valid: boolean; diagnostics: [] }) => void;
        vi.mocked(validateTemplate).mockReturnValue(
            new Promise((resolve) => {
                finish = resolve;
            }),
        );
        const wrapper = mount(Panel, {
            props: {
                entries: { templates: JSON.stringify([builtin]) },
                saving: false,
                layer: "user",
            },
        });
        await flushPromises();
        await wrapper.get('[data-testid="api-request-publish"]').trigger("click");
        // task-253：层是唯一的重置轴（workspaceId prop 已随工作区层一起移除）。
        await wrapper.setProps({ layer: "instance", entries: {} });
        expect(wrapper.find('[data-testid="api-request-body-source"]').exists()).toBe(false);
        finish({ valid: true, diagnostics: [] });
        await flushPromises();
        expect(wrapper.emitted("save")).toBeUndefined();
        wrapper.unmount();
    });

    /**
     * task-426（task-397 真栈审计发现，ui-review E 内容与真实性）：左列按 `latest`（每 id 取
     * **max version**）渲染，详情初始却取 `templates[0]`（**原始数组顺序**）⇒ 存储里旧版本排在
     * 前面时首屏「列表 v2 / 详情 v1」。真栈复现恒定 5 次采样（证据
     * `internal/A03-xihe/evidence/2026-11-14-instance-flow-audit/template-race-samples.json`）。
     * 判据：初始选中必须与列表第一行**同源**，而不是「数组里第一个」。
     */
    it("初始详情版本与列表第一行同源（旧版本排在数组前面也不选它）", async () => {
        const v2 = { ...builtin, version: 2 };
        const wrapper = mount(Panel, {
            props: {
                entries: { templates: JSON.stringify([builtin, v2]) },
                saving: false,
                layer: "instance",
            },
        });
        await flushPromises();

        // 按 data-testid 定位真正的列表行，而不是拿 nav button[0] 当「列表第一行」
        // （内置行按钮只放显示名、版本在同级 span，取 nav button[0] 会随 builtins 是否填充而绿/红漂移）。
        const rows = wrapper.findAll('[data-testid^="api-request-row-"]');
        expect(rows).toHaveLength(1); // 同一 id 的两个版本收敛成一行（max version）
        const firstRow = rows[0]!;
        expect(firstRow.attributes("data-testid")).toBe(`api-request-row-${builtin.id}`);
        // 首行 = max version（v2），不是数组第一个（v1）。
        expect(firstRow.text()).toContain("v2");
        expect(firstRow.text()).not.toContain("v1");

        // task-426 契约：初始详情与列表首行同源（同一版本），不是「数组里第一个」。
        const revisionTrigger = wrapper.get('[aria-label="settings.apiRequest.revisions"]');
        expect(revisionTrigger.text()).toContain("v2");
        const firstRowVersion = firstRow.text().match(/v(\d+)/)?.[1];
        expect(firstRowVersion).toBe("2");
        expect(revisionTrigger.text()).toContain(`v${firstRowVersion}`);

        wrapper.unmount();
    });

    it("does not emit a publication after its scope instance unmounts", async () => {
        let finish!: (value: { valid: boolean; diagnostics: [] }) => void;
        vi.mocked(validateTemplate).mockReturnValue(
            new Promise((resolve) => {
                finish = resolve;
            }),
        );
        const wrapper = mount(Panel, {
            props: {
                entries: { templates: JSON.stringify([builtin]) },
                saving: false,
                layer: "user",
            },
        });
        await flushPromises();
        await wrapper.get('[data-testid="api-request-publish"]').trigger("click");
        wrapper.unmount();
        finish({ valid: true, diagnostics: [] });
        await flushPromises();
        expect(wrapper.emitted("save")).toBeUndefined();
    });

    it("keeps the selection when only entries refresh for the same layer", async () => {
        // task-253：重置判据只剩「层变了」——同层 entries 回填不得把编辑区清掉。
        const wrapper = mount(Panel, {
            props: {
                entries: { templates: JSON.stringify([builtin]) },
                saving: false,
                layer: "user",
            },
        });
        await flushPromises();
        expect(wrapper.find('[data-testid="api-request-body-source"]').exists()).toBe(true);
        await wrapper.setProps({ entries: {} });
        expect(wrapper.find('[data-testid="api-request-body-source"]').exists()).toBe(true);
        wrapper.unmount();
    });
    it("preserves invalid raw source as a draft without invoking publication validation", async () => {
        const wrapper = mount(Panel, { props: { entries: {}, saving: false, layer: "user" } });
        await flushPromises();
        await createDraft(wrapper);
        const raw = "{ broken ${xh.user_input}";
        setJsonDoc(wrapper, "api-request-body-source", raw);
        await flushPromises();
        await wrapper.get('[data-testid="api-request-save-draft"]').trigger("click");
        expect(validateTemplate).not.toHaveBeenCalled();
        const payload = wrapper.emitted("save")![0]![0] as Record<string, string>;
        expect(JSON.parse(payload.templates!)[0]).toMatchObject({
            status: "draft",
            bodySource: raw,
        });
        wrapper.unmount();
    });

    it("shows validation diagnostics and does not save an invalid publication", async () => {
        vi.mocked(validateTemplate).mockResolvedValue({
            valid: false,
            diagnostics: [{ code: "JSON_INVALID", path: "$", message: "Invalid JSON" }],
        });
        const wrapper = mount(Panel, { props: { entries: {}, saving: false, layer: "user" } });
        await flushPromises();
        await createDraft(wrapper);
        await wrapper.get('[data-testid="api-request-publish"]').trigger("click");
        await flushPromises();
        expect(wrapper.emitted("save")).toBeUndefined();
        expect(wrapper.get('[role="alert"]').text()).toContain("JSON_INVALID");
        wrapper.unmount();
    });

    it("appends a new version while preserving the exact published source", async () => {
        const wrapper = mount(Panel, {
            props: {
                entries: { templates: JSON.stringify([builtin]) },
                saving: false,
                layer: "user",
            },
        });
        await flushPromises();
        const edited = builtin.bodySource.replace("user_input", "agent_instructions");
        setJsonDoc(wrapper, "api-request-body-source", edited + " ");
        await flushPromises();
        await wrapper.get('[data-testid="api-request-publish"]').trigger("click");
        await flushPromises();
        const payload = wrapper.emitted("save")![0]![0] as Record<string, string>;
        const records = JSON.parse(payload.templates!);
        expect(records).toHaveLength(2);
        expect(records[0]).toEqual(builtin);
        expect(records[1]).toMatchObject({
            id: builtin.id,
            version: 2,
            bodySource: edited + " ",
            status: "published",
        });
        wrapper.unmount();
    });

    it("does not publish into another selection when validation finishes late", async () => {
        let finish!: (value: { valid: boolean; diagnostics: [] }) => void;
        vi.mocked(validateTemplate).mockReturnValue(
            new Promise((resolve) => {
                finish = resolve;
            }),
        );
        const wrapper = mount(Panel, { props: { entries: {}, saving: false, layer: "user" } });
        await flushPromises();
        await createDraft(wrapper);
        await wrapper.get('[data-testid="api-request-publish"]').trigger("click");
        await wrapper.get('[data-testid="api-request-new"]').trigger("click");
        finish({ valid: true, diagnostics: [] });
        await flushPromises();
        expect(wrapper.emitted("save")).toBeUndefined();
        wrapper.unmount();
    });

    // 2026-11-04 事故回归：保存草稿必须等真实写结果，失败要显式呈现，不能「像成功」。
    it("awaits the injected submit and only claims success after it resolves", async () => {
        let finish!: () => void;
        const submit = vi.fn<() => Promise<void>>(
            () =>
                new Promise<void>((resolve) => {
                    finish = resolve;
                }),
        );
        const wrapper = mount(Panel, {
            props: {
                entries: { templates: JSON.stringify([builtin]) },
                saving: false,
                layer: "user",
                submit,
            },
        });
        await flushPromises();
        await wrapper.get('[data-testid="api-request-save-draft"]').trigger("click");
        await flushPromises();
        expect(submit).toHaveBeenCalledTimes(1);
        // 未 resolve 之前不得回显「已保存」
        expect(wrapper.text()).not.toContain("common.saved");
        expect(wrapper.find('[data-testid="api-request-saving"]').exists()).toBe(true);
        finish();
        await flushPromises();
        expect(wrapper.find('[data-testid="api-request-saving"]').exists()).toBe(false);
        expect(wrapper.emitted("save")).toBeUndefined();
        wrapper.unmount();
    });

    it("surfaces a failed save instead of reporting success", async () => {
        const submit = vi
            .fn<() => Promise<void>>()
            .mockRejectedValue(new Error("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE"));
        const wrapper = mount(Panel, {
            props: {
                entries: { templates: JSON.stringify([builtin]) },
                saving: false,
                layer: "user",
                submit,
            },
        });
        await flushPromises();
        await wrapper.get('[data-testid="api-request-save-draft"]').trigger("click");
        await flushPromises();
        expect(submit).toHaveBeenCalledTimes(1);
        expect(wrapper.text()).toContain("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE");
        wrapper.unmount();
    });

    // A4（用户要求）：格式化只改排版，不改语义；非法 JSON 就地报错且原文不动。
    it("formats the source with two-space indentation without changing semantics", async () => {
        const wrapper = mount(Panel, {
            props: {
                entries: { templates: JSON.stringify([builtin]) },
                saving: false,
                layer: "user",
            },
        });
        await flushPromises();
        const compact =
            '{"model":"${xh.model}","messages":[{"role":"user","content":"${xh.user_input}"}],"stream":true}';
        setJsonDoc(wrapper, "api-request-body-source", compact);
        await flushPromises();
        await wrapper.get('[data-testid="api-request-body-source-format"]').trigger("click");
        const formatted = jsonDocText(wrapper, "api-request-body-source");
        expect(formatted).toBe(JSON.stringify(JSON.parse(compact), null, 2));
        expect(formatted).toContain('\n  "model"');
        expect(formatted).toContain("${xh.user_input}");
        expect(JSON.parse(formatted)).toEqual(JSON.parse(compact));
        wrapper.unmount();
    });

    it("rejects invalid JSON without rewriting the source", async () => {
        const wrapper = mount(Panel, {
            props: {
                entries: { templates: JSON.stringify([builtin]) },
                saving: false,
                layer: "user",
            },
        });
        await flushPromises();
        const invalid = '{"model": "x",';
        setJsonDoc(wrapper, "api-request-body-source", invalid);
        await flushPromises();
        await wrapper.get('[data-testid="api-request-body-source-format"]').trigger("click");
        expect(jsonDocText(wrapper, "api-request-body-source")).toBe(invalid);
        // task-34：JSON 解析错误现在由 JsonFieldEditor 自己渲染（编辑器内错误行），不再走面板的 role=alert。
        const alert = wrapper.find('[data-testid="api-request-body-source-error"]');
        expect(alert.text().length).toBeGreaterThan(0);
        wrapper.unmount();
    });
});

describe("API request template empty state", () => {
    function mountPanel() {
        return mount(Panel, {
            props: { entries: { templates: JSON.stringify([]) }, saving: false, layer: "user" },
        });
    }

    it("空态只说明没有模板，新建入口保持在列表头部", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        const empty = wrapper.get('[data-testid="api-request-empty"]');
        expect(empty.text()).toContain("settings.apiRequest.empty");
        expect(wrapper.find('[data-testid="api-request-new"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("点列表新建进入空草稿详情，类型选择在表单内", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        expect(wrapper.find('[data-testid="api-request-body-source"]').exists()).toBe(false);
        await wrapper.get('[data-testid="api-request-new"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="api-request-body-source"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="api-request-draft-type"]').exists()).toBe(true);
        wrapper.unmount();
    });

    /**
     * task-34（用户报障 ②）：**进页即格式化 + 高亮**。
     *
     * <p>用户原话「JSON 仍然没有默认格式化以及 JSON 代码高亮」。旧实现只有一枚手点「格式化」
     * 按钮（无高亮）；换成 `JsonFieldEditor` 后，第一次拿到非空正文就按 2 空格格式化，
     * 并由 CodeMirror 提供语法高亮。</p>
     */
    /**
     * task-34（用户报障 ②）：**格式化与高亮都由编辑器负责**。
     *
     * <p>面板自身不再有「格式化」按钮（旧实现 `JSON.stringify(parsed, null, 2)`），改由
     * `JsonFieldEditor` 提供：它在第一次拿到非空正文时按 2 空格格式化一次，并渲染 CM6 高亮。
     * 这里钉两件事：① 点编辑器自带格式化后文档是 2 空格缩进；② 编辑器产生 highlight span。</p>
     */
    it("task-34: 编辑器自带格式化 + 高亮（面板不再自带格式化按钮）", async () => {
        const wrapper = mount(Panel, { props: { entries: {}, saving: false, layer: "user" } });
        await flushPromises();
        await createDraft(wrapper);
        const compact = '{"model":"${xh.model}","stream":true}';
        setJsonDoc(wrapper, "api-request-body-source", compact);
        await flushPromises();
        await wrapper.get('[data-testid="api-request-body-source-format"]').trigger("click");
        await flushPromises();

        const text = jsonDocText(wrapper, "api-request-body-source");
        expect(text).toBe(JSON.stringify(JSON.parse(compact), null, 2));
        expect(text.split("\n")[1]).toMatch(/^ {2}"/);
        expect(
            jsonEditorView(wrapper, "api-request-body-source").dom.querySelectorAll("span").length,
        ).toBeGreaterThan(0);
    });

    it("没有可用类型时列表新建按钮禁用", async () => {
        vi.mocked(listApiInputTypes).mockResolvedValue({ types: [] } as Awaited<
            ReturnType<typeof listApiInputTypes>
        >);
        const wrapper = mountPanel();
        await flushPromises();
        expect(wrapper.get('[data-testid="api-request-new"]').attributes("disabled")).toBeDefined();
        wrapper.unmount();
    });
});
/** task-152：类型选择仍有 240px 下限；入口从列表头移到新建草稿详情内。 */
describe("API request template · task-152 面板下限", () => {
    it("草稿类型面板带 240px 下限（min-w-60），四类选项全部渲染", async () => {
        vi.mocked(listApiInputTypes).mockResolvedValue({
            types: [
                { apiTypeId: "openai-chat-completions", version: 1, operation: "chat" },
                { apiTypeId: "openai-responses", version: 1, operation: "chat" },
                { apiTypeId: "anthropic-messages", version: 1, operation: "chat" },
                { apiTypeId: "gemini-generate-content", version: 1, operation: "chat" },
            ],
        } as Awaited<ReturnType<typeof listApiInputTypes>>);
        const wrapper = mount(Panel, {
            props: {
                entries: { templates: JSON.stringify([builtin]) },
                saving: false,
                layer: "user",
            },
            attachTo: document.body,
        });
        await flushPromises();
        await wrapper.get('[data-testid="api-request-new"]').trigger("click");
        await flushPromises();
        await openSelect(wrapper, '[data-testid="api-request-draft-type"]');

        const content = wrapper.find('[data-slot="select-content"]');
        expect(content.exists()).toBe(true);
        expect(content.classes()).toContain("min-w-60");
        expect(content.findAll('[role="option"]')).toHaveLength(4);
        wrapper.unmount();
    });
});

describe("API request template · 草稿内选择类型（task-1690）", () => {
    it("先建空草稿，再在表单里选择类型并加载内置正文", async () => {
        const wrapper = mount(Panel, { props: { entries: {}, saving: false, layer: "user" } });
        await flushPromises();

        await wrapper.get('[data-testid="api-request-new"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="api-request-type"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="api-request-draft-type"]').exists()).toBe(true);
        expect(
            wrapper.get('[data-testid="api-request-save-draft"]').attributes("disabled"),
        ).toBeDefined();
        expect(jsonDocText(wrapper, "api-request-body-source")).toBe("");

        await setSelectValue(
            wrapper,
            '[data-testid="api-request-draft-type"]',
            `${builtin.apiTypeId}@1`,
        );
        await flushPromises();
        expect(
            wrapper.get('[data-testid="api-request-save-draft"]').attributes("disabled"),
        ).toBeUndefined();
        expect(jsonDocText(wrapper, "api-request-body-source")).toContain('"model"');
        wrapper.unmount();
    });

    it("没有内置正文的类型禁用并显示原因", async () => {
        vi.mocked(listApiInputTypes).mockResolvedValue({
            types: [
                { apiTypeId: builtin.apiTypeId, version: 1, operation: "chat" },
                { apiTypeId: "openai-responses", version: 1, operation: "chat" },
            ],
        } as Awaited<ReturnType<typeof listApiInputTypes>>);
        const wrapper = mount(Panel, {
            props: { entries: {}, saving: false, layer: "user" },
            attachTo: document.body,
        });
        await flushPromises();
        await wrapper.get('[data-testid="api-request-new"]').trigger("click");
        await flushPromises();
        await openSelect(wrapper, '[data-testid="api-request-draft-type"]');

        const unsupported = wrapper
            .findAllComponents(SelectItem)
            .find((item) => item.props("value") === "openai-responses@1");
        expect(unsupported).toBeTruthy();
        expect(unsupported!.props("disabled")).toBe(true);
        expect(unsupported!.text()).toContain("settings.apiRequest.defaultUnavailable");
        wrapper.unmount();
    });

    it("所有类型都缺内置正文时不给新建死入口", async () => {
        vi.mocked(listApiInputTypes).mockResolvedValue({
            types: [{ apiTypeId: "openai-responses", version: 1, operation: "chat" }],
        } as Awaited<ReturnType<typeof listApiInputTypes>>);
        const wrapper = mount(Panel, { props: { entries: {}, saving: false, layer: "user" } });
        await flushPromises();

        expect(wrapper.get('[data-testid="api-request-new"]').attributes("disabled")).toBeDefined();
        wrapper.unmount();
    });

    it("已有模板不提供类型选择", async () => {
        const wrapper = mount(Panel, {
            props: {
                entries: { templates: JSON.stringify([builtin]) },
                saving: false,
                layer: "user",
            },
        });
        await flushPromises();

        expect(wrapper.find('[data-testid="api-request-draft-type"]').exists()).toBe(false);
        expect(wrapper.find('[aria-label="settings.apiRequest.revisions"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("取消草稿回到空态且不产生保存记录", async () => {
        const wrapper = mount(Panel, { props: { entries: {}, saving: false, layer: "user" } });
        await flushPromises();
        await createDraft(wrapper);
        expect(wrapper.find('[data-testid="api-request-name"]').exists()).toBe(true);

        await wrapper.get('[data-testid="api-request-cancel-draft"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="api-request-name"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="api-request-body-source"]').exists()).toBe(false);
        expect(wrapper.emitted("save")).toBeUndefined();
        const dirty = wrapper.emitted("dirty");
        expect(dirty?.[dirty.length - 1]).toEqual([false]);
        wrapper.unmount();
    });

    it("选择类型后保存草稿，落库记录带所选 API 类型", async () => {
        const wrapper = mount(Panel, { props: { entries: {}, saving: false, layer: "user" } });
        await flushPromises();
        await createDraft(wrapper);
        await wrapper.get('[data-testid="api-request-save-draft"]').trigger("click");
        await flushPromises();

        const payload = wrapper.emitted("save")![0]![0] as Record<string, string>;
        expect(JSON.parse(payload.templates!)[0]).toMatchObject({
            apiTypeId: builtin.apiTypeId,
            apiTypeVersion: 1,
            status: "draft",
        });
        wrapper.unmount();
    });
});

describe("ContextTemplatesPanel dirty 上报（task-26）", () => {
    function mountTemplates(entries: Record<string, string>, layer: "user" | "instance" = "user") {
        return mount(Panel, { props: { entries, saving: false, layer } });
    }

    it("选中已存模板不算改动；改名才脏；改回原值回落", async () => {
        const wrapper = mountTemplates({ templates: JSON.stringify([builtin]) });
        await flushPromises();
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);

        await wrapper.get('[data-testid="api-request-name"]').setValue("Renamed");
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([true]);

        await wrapper.get('[data-testid="api-request-name"]').setValue(builtin.name);
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);
        wrapper.unmount();
    });

    it("新建模板（尚未落库）即为脏；空 entries 下不脏", async () => {
        const empty = mountTemplates({});
        await flushPromises();
        expect(empty.emitted("dirty")?.at(-1)).toEqual([false]);
        empty.unmount();

        const wrapper = mountTemplates({ templates: JSON.stringify([builtin]) });
        await flushPromises();
        await wrapper.get('[data-testid="api-request-new"]').trigger("click");
        await flushPromises();
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([true]);
        wrapper.unmount();
    });

    it("卸载时归零（父层切域后不会留一个幽灵脏域）", async () => {
        const wrapper = mountTemplates({ templates: JSON.stringify([builtin]) });
        await flushPromises();
        await wrapper.get('[data-testid="api-request-name"]').setValue("Renamed");
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([true]);
        wrapper.unmount();
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);
    });
});
