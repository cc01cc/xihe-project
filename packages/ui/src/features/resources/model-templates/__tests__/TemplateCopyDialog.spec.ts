import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { i18n } from "../../../../i18n";
import TemplateCopyDialog from "../TemplateCopyDialog.vue";
import type { TemplateRow } from "../templateLibrary";

const source: TemplateRow = {
    id: "builtin-1",
    version: 2,
    name: "OpenAI Chat",
    description: "Built-in template",
    apiTypeId: "openai-chat-completions",
    apiTypeVersion: 1,
    bodySource: '{"model":"x"}',
    status: "published",
    layer: "instance",
};

const XH_USER_INPUT = "$".concat("{xh.user_input}");
const EMBEDDING_BODY = `{"input":${JSON.stringify(XH_USER_INPUT)}}`;
const EMBEDDING_BODY_PRETTY = `{\n  "input": ${JSON.stringify(XH_USER_INPUT)}\n}`;

function mountDialog(overrides: Record<string, unknown> = {}) {
    return mount(TemplateCopyDialog, {
        props: {
            open: true,
            source,
            saving: false,
            error: "",
            diagnostics: [],
            ...overrides,
        },
        global: {
            plugins: [i18n],
            stubs: {
                Dialog: { template: "<div><slot /></div>" },
                DialogContent: { template: '<div v-bind="$attrs"><slot /></div>' },
                DialogHeader: { template: "<div><slot /></div>" },
                DialogTitle: { template: "<div><slot /></div>" },
                DialogDescription: { template: "<div><slot /></div>" },
                DialogFooter: { template: "<div><slot /></div>" },
            },
        },
    });
}

describe("TemplateCopyDialog", () => {
    it("starts from the source body and only reveals raw JSON under advanced", () => {
        const wrapper = mountDialog();

        expect(wrapper.get('[data-testid="model-template-copy-name"]').element).toHaveProperty(
            "value",
            `OpenAI Chat ${i18n.global.t("resources.modelTemplates.copySuffix")}`,
        );
        expect(wrapper.get('[data-testid="model-template-copy-body"]').element).toHaveProperty(
            "value",
            '{\n  "model": "x"\n}',
        );
        expect(
            wrapper.get('[data-testid="model-template-copy-description"]').element,
        ).toHaveProperty("value", i18n.global.t("resources.modelTemplates.editorCopyDescription"));
        expect(wrapper.get('[data-testid="model-template-copy-advanced"]').text()).toContain(
            i18n.global.t("resources.modelTemplates.copyAdvanced"),
        );
    });

    it("keeps a user-owned template description unchanged", () => {
        const wrapper = mountDialog({
            source: { ...source, layer: "user", description: "My own description" },
        });

        expect(
            wrapper.get('[data-testid="model-template-copy-description"]').element,
        ).toHaveProperty("value", "My own description");
    });

    it("submits a draft or a published copy with the edited body", async () => {
        const wrapper = mountDialog();
        await wrapper.get('[data-testid="model-template-copy-name"]').setValue("My copy");
        await wrapper.get('[data-testid="model-template-copy-description"]').setValue("Mine");
        await wrapper
            .get('[data-testid="model-template-copy-body"]')
            .setValue('{"model":"custom"}');

        await wrapper.get('[data-testid="model-template-copy-draft"]').trigger("click");
        expect(wrapper.emitted("submit")?.at(-1)?.[0]).toEqual({
            name: "My copy",
            description: "Mine",
            bodySource: '{"model":"custom"}',
            publish: false,
            apiTypeId: "openai-chat-completions",
            apiTypeVersion: 1,
        });

        await wrapper.get('[data-testid="model-template-copy-publish"]').trigger("click");
        expect(wrapper.emitted("submit")?.at(-1)?.[0]).toMatchObject({ publish: true });
    });

    it("stops an empty name locally without emitting", async () => {
        const wrapper = mountDialog();
        await wrapper.get('[data-testid="model-template-copy-name"]').setValue("  ");
        await wrapper.get('[data-testid="model-template-copy-draft"]').trigger("click");

        expect(wrapper.emitted("submit")).toBeUndefined();
        expect(wrapper.get('[data-testid="model-template-copy-error"]').text()).toContain(
            i18n.global.t("resources.modelTemplates.copyNameRequired"),
        );
    });

    it("confirms the API type and rebuilds the default body when it changes", async () => {
        const wrapper = mountDialog({
            typeOptions: [
                {
                    apiTypeId: "openai-chat-completions",
                    apiTypeVersion: 1,
                    bodySource: '{"model":"x"}',
                },
                {
                    apiTypeId: "openai-embeddings",
                    apiTypeVersion: 1,
                    bodySource: EMBEDDING_BODY,
                },
            ],
        });

        await wrapper
            .get('[data-testid="model-template-copy-type"]')
            .setValue("openai-embeddings@1");
        expect(wrapper.get('[data-testid="model-template-copy-body"]').element).toHaveProperty(
            "value",
            EMBEDDING_BODY_PRETTY,
        );

        await wrapper.get('[data-testid="model-template-copy-draft"]').trigger("click");
        expect(wrapper.emitted("submit")?.at(-1)?.[0]).toMatchObject({
            apiTypeId: "openai-embeddings",
            apiTypeVersion: 1,
            bodySource: EMBEDDING_BODY_PRETTY,
        });
    });
});
