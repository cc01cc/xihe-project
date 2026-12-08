import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { i18n } from "../../../../i18n";
import TemplateEditorDialog from "../TemplateEditorDialog.vue";

const mocks = vi.hoisted(() => ({
    readTemplateConfig: vi.fn<(layer: "instance" | "user") => Promise<Record<string, string>>>(),
    requestMock: vi.fn<(path: string, init?: RequestInit) => Promise<unknown>>(),
}));

vi.mock("@/components/settings/ContextTemplatesPanel.vue", () => ({
    default: {
        name: "ContextTemplatesPanel",
        props: ["entries", "saving", "layer", "submit", "initialTemplateId", "initialVersion"],
        emits: ["dirty"],
        template: '<div data-testid="editor-panel-stub">{{ layer }}</div>',
    },
}));

vi.mock("../../../../services/apiRequestTemplates", () => ({
    readTemplateConfig: mocks.readTemplateConfig,
}));

vi.mock("../../../../composables/api", () => ({
    request: mocks.requestMock,
}));

function mountDialog(props: Record<string, unknown> = {}) {
    return mount(TemplateEditorDialog, {
        props: {
            open: true,
            layer: "user",
            initialTemplateId: "custom-1",
            initialVersion: 2,
            ...props,
        },
        global: { plugins: [i18n] },
        attachTo: document.body,
    });
}

function q<T extends Element = HTMLElement>(selector: string): T {
    const node = document.body.querySelector<T>(selector);
    if (!node) throw new Error("missing node: " + selector);
    return node;
}

let wrappers: Array<ReturnType<typeof mount>> = [];

beforeEach(() => {
    vi.clearAllMocks();
    mocks.readTemplateConfig.mockResolvedValue({
        templates: "[]",
        connectionDefaultTemplates:
            '{"conn-1":{"layer":"instance","templateId":"builtin","version":1}}',
    });
    mocks.requestMock.mockResolvedValue({});
});

afterEach(() => {
    for (const wrapper of wrappers) wrapper.unmount();
    wrappers = [];
    document.body.innerHTML = "";
});

describe("TemplateEditorDialog", () => {
    it("loads the full model-config layer and saves the merged entries", async () => {
        const wrapper = mountDialog();
        wrappers.push(wrapper);
        await flushPromises();

        expect(mocks.readTemplateConfig).toHaveBeenCalledWith("user");
        const panel = wrapper.findComponent({ name: "ContextTemplatesPanel" });
        expect(panel.props("layer")).toBe("user");
        expect(panel.props("initialTemplateId")).toBe("custom-1");
        expect(panel.props("initialVersion")).toBe(2);
        expect(panel.props("entries")).toMatchObject({
            connectionDefaultTemplates: expect.any(String),
        });

        const next = {
            templates: '[{"id":"custom-1"}]',
            connectionDefaultTemplates: '{"conn-1":{}}',
        };
        await (panel.props("submit") as (entries: Record<string, string>) => Promise<void>)(next);

        expect(mocks.requestMock).toHaveBeenCalledWith("/config/user/model-config", {
            method: "PUT",
            body: JSON.stringify(next),
        });
        expect(wrapper.emitted("saved")).toHaveLength(1);
    });

    it("shows a load failure instead of an empty editor", async () => {
        mocks.readTemplateConfig.mockRejectedValue(new Error("config down"));
        const wrapper = mountDialog();
        wrappers.push(wrapper);
        await flushPromises();

        expect(q('[data-testid="model-template-editor-error"]').textContent).toContain(
            i18n.global.t("resources.modelTemplates.editorLoadFailed"),
        );
        expect(wrapper.findComponent({ name: "ContextTemplatesPanel" }).exists()).toBe(false);
    });
});
