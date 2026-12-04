import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import AgentTemplatesPanel from "../AgentTemplatesPanel.vue";
import { setSelectValue } from "../../../test-utils/select";

describe("AgentTemplatesPanel (PLAN-0374 T3.3)", () => {
    beforeEach(() => {
        // The role editor now hosts the credential block, which reads the credentials store.
        setActivePinia(createPinia());
    });

    it("gives every template form control a real accessible name", () => {
        const wrapper = mount(AgentTemplatesPanel, {
            props: { entries: {} },
            global: { plugins: [i18n] },
        });

        for (const testId of [
            "agent-template-name",
            "agent-template-description",
            "agent-template-prompt",
            "agent-template-tool-mode",
            "agent-template-role",
            "agent-template-provider",
            "agent-template-model",
        ]) {
            expect(
                wrapper.get(`[data-testid="${testId}"]`).attributes("aria-label"),
                testId + " must not rely on a wrapping label or placeholder",
            ).toBeTruthy();
        }
    });

    it("persists only the frozen template fields and canonical role permission atoms", async () => {
        const wrapper = mount(AgentTemplatesPanel, {
            props: { entries: {} },
            global: { plugins: [i18n] },
        });

        await wrapper.get('[data-testid="agent-role-name"]').setValue("Reader");
        await wrapper.get('[data-testid="agent-role-add-permission"]').trigger("click");
        await setSelectValue(wrapper, '[data-testid="agent-role-action-0"]', "read");
        await wrapper.get('[data-testid="agent-role-resource-0"]').setValue("src/*");
        await wrapper.get('[data-testid="agent-role-form"]').trigger("submit");
        const roleSave = wrapper.emitted("save")?.at(-1)?.[0] as Record<string, string>;
        const [role] = JSON.parse(roleSave.presets) as Array<{
            id: string;
            name: string;
            permissions: unknown[];
        }>;
        expect(role).toMatchObject({
            name: "Reader",
            permissions: [{ actionClass: "read", resource: "src/*" }],
        });
        expect(role.id).toMatch(/^[0-9a-f-]{36}$/i);
        await wrapper.setProps({ entries: roleSave, saving: true });
        await wrapper.setProps({ saving: false });
        await wrapper.get(`[data-testid="agent-role-edit-${role.id}"]`).trigger("click");
        await wrapper.get('[data-testid="agent-role-name"]').setValue("Reader v2");
        await wrapper.get('[data-testid="agent-role-form"]').trigger("submit");
        const roleUpdate = wrapper.emitted("save")?.at(-1)?.[0] as Record<string, string>;

        expect(JSON.parse(roleUpdate.presets)).toMatchObject([
            {
                id: role.id,
                name: "Reader v2",
                permissions: [{ actionClass: "read", resource: "src/*" }],
            },
        ]);
        await wrapper.setProps({ entries: roleUpdate, saving: true });
        await wrapper.setProps({ saving: false });

        await wrapper.get('[data-testid="agent-template-name"]').setValue("Workspace Reader");
        await wrapper
            .get('[data-testid="agent-template-description"]')
            .setValue("Reads project files");
        await wrapper
            .get('[data-testid="agent-template-prompt"]')
            .setValue("Answer using project sources.");
        await setSelectValue(wrapper, '[data-testid="agent-template-tool-mode"]', "workspace");
        await setSelectValue(wrapper, '[data-testid="agent-template-role"]', role.id);
        await wrapper.get('[data-testid="agent-template-provider"]').setValue("openai");
        await wrapper.get('[data-testid="agent-template-model"]').setValue("gpt-example");
        await wrapper.get('[data-testid="agent-template-form"]').trigger("submit");
        await flushPromises();

        const templateSave = wrapper.emitted("save")?.at(-1)?.[0] as Record<string, string>;
        const [template] = JSON.parse(templateSave.templates) as Array<Record<string, unknown>>;
        expect(template).toMatchObject({
            name: "Workspace Reader",
            description: "Reads project files",
            systemPrompt: "Answer using project sources.",
            toolMode: "workspace",
            provider: "openai",
            model: "gpt-example",
            presetId: role.id,
        });
        expect(Object.keys(template).sort()).toEqual([
            "description",
            "id",
            "model",
            "name",
            "presetId",
            "provider",
            "systemPrompt",
            "toolMode",
        ]);
        expect(JSON.stringify(template)).not.toMatch(/secret|api.?key|token/i);
        await wrapper.setProps({ entries: templateSave, saving: true });
        await wrapper.setProps({ saving: false });
        expect(wrapper.get(`[data-testid="agent-template-edit-${template.id}"]`).text()).toBe(
            "编辑模板",
        );
    });

    it("requires confirmation before removing a template", async () => {
        const template = {
            id: "template-1",
            name: "Existing",
            description: "",
            systemPrompt: "Keep stable",
            toolMode: "none",
        };
        const wrapper = mount(AgentTemplatesPanel, {
            props: { entries: { presets: "[]", templates: JSON.stringify([template]) } },
            global: { plugins: [i18n] },
        });
        const remove = wrapper.get('[data-testid="agent-template-delete-template-1"]');
        await remove.trigger("click");
        expect(wrapper.emitted("save")).toBeUndefined();
        await remove.trigger("click");
        const saved = wrapper.emitted("save")?.[0]?.[0] as Record<string, string>;
        expect(JSON.parse(saved.templates)).toEqual([]);
        await wrapper.setProps({ entries: saved, saving: true });
        await wrapper.setProps({ saving: false });
    });

    it("fails closed when the stored layer contains malformed JSON", async () => {
        const wrapper = mount(AgentTemplatesPanel, {
            props: { entries: { presets: "{broken", templates: "[]" } },
            global: { plugins: [i18n] },
        });

        expect(wrapper.get('[role="alert"]').exists()).toBe(true);
        expect(
            (wrapper.get('[data-testid="agent-template-save"]').element as HTMLButtonElement)
                .disabled,
        ).toBe(true);
        expect(
            (wrapper.get('[data-testid="agent-role-save"]').element as HTMLButtonElement).disabled,
        ).toBe(true);
        expect(wrapper.emitted("save")).toBeUndefined();
    });

    it("retains form values when a layer write fails", async () => {
        const wrapper = mount(AgentTemplatesPanel, {
            props: { entries: {}, saving: false },
            global: { plugins: [i18n] },
        });
        await wrapper.get('[data-testid="agent-template-name"]').setValue("Retryable template");
        await wrapper.get('[data-testid="agent-template-prompt"]').setValue("Keep this draft");
        await wrapper.get('[data-testid="agent-template-form"]').trigger("submit");
        await wrapper.setProps({ saving: true });
        await wrapper.setProps({ saving: false });

        expect(
            (wrapper.get('[data-testid="agent-template-name"]').element as HTMLInputElement).value,
        ).toBe("Retryable template");
        expect(
            (wrapper.get('[data-testid="agent-template-prompt"]').element as HTMLTextAreaElement)
                .value,
        ).toBe("Keep this draft");
        expect(wrapper.get('[role="alert"]').text()).toContain("编辑内容已保留");
    });

    it("fails closed when array values do not match the stored contract", async () => {
        const wrapper = mount(AgentTemplatesPanel, {
            props: { entries: { presets: "[null]", templates: "[]" } },
            global: { plugins: [i18n] },
        });

        expect(wrapper.get('[role="alert"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="agent-role-save"]').attributes("disabled")).toBeDefined();
        expect(wrapper.emitted("save")).toBeUndefined();
    });
});

describe("AgentTemplatesPanel dirty 上报（task-26）", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
    });

    it("载入即不脏；改模板名才脏；改回原样回落", async () => {
        const wrapper = mount(AgentTemplatesPanel, {
            props: { entries: {} },
            global: { plugins: [i18n] },
        });
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);

        await wrapper.get('[data-testid="agent-template-name"]').setValue("Reviewer");
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([true]);

        await wrapper.get('[data-testid="agent-template-name"]').setValue("");
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);
        wrapper.unmount();
    });

    it("角色表单的权限集合顺序不同不算改动（比排序后的文本，不比原顺序）", async () => {
        const wrapper = mount(AgentTemplatesPanel, {
            props: {
                entries: {
                    presets: JSON.stringify([
                        {
                            id: "role-1",
                            name: "Reader",
                            permissions: [
                                { actionClass: "read", resource: "src/*" },
                                { actionClass: "write", resource: "docs/*" },
                            ],
                        },
                    ]),
                },
            },
            global: { plugins: [i18n] },
        });
        await wrapper.get('[data-testid="agent-role-edit-role-1"]').trigger("click");
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);
        await wrapper.get('[data-testid="agent-role-name"]').setValue("Reader v2");
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([true]);
        await wrapper.get('[data-testid="agent-role-name"]').setValue("Reader");
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);
        wrapper.unmount();
    });

    it("保存后父层回填 entries ⇒ 自然回落 false；卸载归零", async () => {
        const wrapper = mount(AgentTemplatesPanel, {
            props: { entries: {} },
            global: { plugins: [i18n] },
        });
        await wrapper.get('[data-testid="agent-template-name"]').setValue("Reviewer");
        await wrapper.get('[data-testid="agent-template-prompt"]').setValue("Be terse.");
        await wrapper.get('[data-testid="agent-template-form"]').trigger("submit");
        const saved = wrapper.emitted("save")?.at(-1)?.[0] as Record<string, string>;
        await wrapper.setProps({ entries: saved, saving: true });
        await wrapper.setProps({ saving: false });
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);
        wrapper.unmount();
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);
    });
});
