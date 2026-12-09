/**
 * task-964（944 B2/B3）：实例层内置 API 请求模板「可见、只读、行级复制」。
 *
 * 判据不硬编码具体内置 id/名称：输入是任取的一条 published 内置投影，
 * 期望是「按 API Type 本地化名 + 内置后缀」以及「复制后变成新 id 的可编辑草稿」。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import Panel from "../ContextTemplatesPanel.vue";
import { i18n } from "../../../i18n";
import {
    listApiInputTypes,
    listProviderConnections,
} from "../../../services/providerConnectionService";
import {
    probeTemplate,
    readTemplateConfig,
    validateTemplate,
} from "../../../services/apiRequestTemplates";
import type * as apiRequestTemplatesModule from "../../../services/apiRequestTemplates";

vi.mock("../../../services/providerConnectionService", () => ({
    listApiInputTypes: vi.fn<typeof listApiInputTypes>(),
    listProviderConnections: vi.fn<typeof listProviderConnections>(),
}));
vi.mock("../../../services/apiRequestTemplates", async (importOriginal) => ({
    ...(await importOriginal<typeof apiRequestTemplatesModule>()),
    readTemplateConfig: vi.fn<typeof readTemplateConfig>(),
    validateTemplate: vi.fn<typeof validateTemplate>(),
    probeTemplate: vi.fn<typeof probeTemplate>(),
}));
vi.mock("vue-sonner", () => ({
    toast: {
        info: vi.fn<(message: string) => void>(),
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
    },
}));

const builtin = {
    id: "builtin-any",
    version: 2,
    name: "OpenAI Chat Completions · Built-in",
    apiTypeId: "openai-chat-completions",
    apiTypeVersion: 1,
    bodySource: '{"model":"${xh.model}","messages":[]}',
    status: "published" as const,
};

function mountPanel() {
    return mount(Panel, {
        props: {
            entries: { templates: JSON.stringify([builtin]) },
            saving: false,
            layer: "instance",
        },
        global: { plugins: [i18n] },
    });
}

function mountUserPanel() {
    return mount(Panel, {
        props: {
            entries: {},
            saving: false,
            layer: "user",
        },
        global: { plugins: [i18n] },
    });
}

beforeEach(() => {
    vi.clearAllMocks();
    i18n.global.locale.value = "zh-Hans";
    vi.mocked(listApiInputTypes).mockResolvedValue({
        types: [{ apiTypeId: builtin.apiTypeId, version: 1, operation: "chat" }],
    } as Awaited<ReturnType<typeof listApiInputTypes>>);
    vi.mocked(readTemplateConfig).mockResolvedValue({
        templates: JSON.stringify([builtin]),
    });
    vi.mocked(validateTemplate).mockResolvedValue({ valid: true, diagnostics: [] });
    vi.mocked(listProviderConnections).mockResolvedValue({
        connections: [
            {
                id: "conn-1",
                providerId: "xiaomi",
                connectionKey: "default",
                apiTypeId: builtin.apiTypeId,
                apiTypeVersion: 1,
                operation: "chat",
                label: "Xiaomi default",
                scope: "USER",
                modelDiscovery: "manual",
                manualModels: ["mimo-v2.6-flash"],
                hasKey: true,
                enabled: true,
                status: "READY",
                revision: 3,
            },
        ],
    } as Awaited<ReturnType<typeof listProviderConnections>>);
    vi.mocked(probeTemplate).mockResolvedValue({
        outcome: "ok",
        httpStatus: 200,
        first200: '{"id":"chatcmpl-1","choices":[]}',
        elapsedMs: 812,
        errorCode: null,
    });
});

afterEach(() => {
    i18n.global.locale.value = "zh-Hans";
});

describe("API request built-ins · task-964", () => {
    it("task-2164：面板标题来自资源命名空间，不依赖设置页已删除的旧键", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        const title = wrapper.get('[data-testid="model-config-panel"]').text();
        expect(title).toContain(i18n.global.t("resources.modelTemplates.navLabel"));
        for (const key of [
            "settings.ia.modelSectionTemplates",
            "settings.ia.modelSectionTemplatesHint",
            "settings.ia.modelTemplatesMovedBody",
            "settings.ia.modelTemplatesMovedAction",
        ]) {
            expect(i18n.global.te(key)).toBe(false);
            expect(title).not.toContain(key);
        }
    });

    it("中文界面用本地化内置名，不直出 Built-in / default v2 / @1", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        const nav = wrapper.get('nav[aria-label="请求模板"]');
        // 期望值从 i18n 派生（task-1011 把显示名改为英文全称），不在这里再抄一遍字面量。
        expect(nav.text()).toContain(
            `${i18n.global.t("settings.apiTypeOpenaiChatCompletions")}（内置）`,
        );
        expect(nav.text()).not.toContain("Built-in");
        expect(nav.text()).not.toContain("default v2");
        expect(wrapper.text()).not.toContain("@1");
        wrapper.unmount();
    });

    it("实例层内置行只读，且提供行级复制入口", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        const name = wrapper.get('[data-testid="api-request-name"]');
        expect((name.element as HTMLInputElement).disabled).toBe(true);
        expect(wrapper.find('[data-testid="api-request-save-draft"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="api-request-publish"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="api-request-builtin-readonly"]').text()).toContain(
            "只读",
        );
        expect(wrapper.find(`[data-testid="api-request-copy-${builtin.id}"]`).exists()).toBe(true);
        wrapper.unmount();
    });

    it("复制后得到新 id 的可编辑草稿，可改名并保存", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        await wrapper.get(`[data-testid="api-request-copy-${builtin.id}"]`).trigger("click");
        await flushPromises();

        const name = wrapper.get('[data-testid="api-request-name"]');
        expect((name.element as HTMLInputElement).disabled).toBe(false);
        expect((name.element as HTMLInputElement).value).toContain("副本");
        expect(wrapper.find('[data-testid="api-request-builtin-readonly"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="api-request-save-draft"]').exists()).toBe(true);

        await name.setValue("My copy");
        await wrapper.get('[data-testid="api-request-save-draft"]').trigger("click");
        await flushPromises();
        const payload = wrapper.emitted("save")![0]![0] as Record<string, string>;
        const records = JSON.parse(payload.templates!) as Array<Record<string, unknown>>;
        expect(records).toHaveLength(2);
        expect(records.some((item) => item.id === builtin.id)).toBe(true);
        const copy = records.find((item) => item.id !== builtin.id)!;
        expect(copy).toMatchObject({
            name: "My copy",
            version: 1,
            status: "draft",
            bodySource: builtin.bodySource,
        });
        wrapper.unmount();
    });

    it("英文界面保持 · Built-in，不出现中文本地化后缀", async () => {
        i18n.global.locale.value = "en";
        const wrapper = mountPanel();
        await flushPromises();
        const nav = wrapper.get('nav[aria-label="Request templates"]');
        expect(nav.text()).toContain("OpenAI Chat Completions · Built-in");
        expect(nav.text()).not.toContain("（内置）");
        expect(wrapper.text()).not.toContain("@1");
        wrapper.unmount();
    });

    it("用户层列出实例内置（只读），复制后只保存用户自己的模板", async () => {
        const wrapper = mountUserPanel();
        await flushPromises();
        const nav = wrapper.get('nav[aria-label="请求模板"]');
        expect(nav.text()).toContain("内置模板（只读）");
        expect(nav.text()).toContain(
            `${i18n.global.t("settings.apiTypeOpenaiChatCompletions")}（内置）`,
        );
        const row = wrapper.get(`[data-testid="api-request-builtin-row-${builtin.id}"]`);
        await row.get("button").trigger("click");
        await flushPromises();
        expect(
            (wrapper.get('[data-testid="api-request-name"]').element as HTMLInputElement).disabled,
        ).toBe(true);
        expect(wrapper.find('[data-testid="api-request-save-draft"]').exists()).toBe(false);

        await wrapper.get(`[data-testid="api-request-copy-${builtin.id}"]`).trigger("click");
        await flushPromises();
        expect(
            (wrapper.get('[data-testid="api-request-name"]').element as HTMLInputElement).disabled,
        ).toBe(false);
        await wrapper.get('[data-testid="api-request-save-draft"]').trigger("click");
        await flushPromises();
        const payload = wrapper.emitted("save")![0]![0] as Record<string, string>;
        const records = JSON.parse(payload.templates!) as Array<Record<string, unknown>>;
        expect(records).toHaveLength(1);
        expect(records[0]!.id).not.toBe(builtin.id);
        expect(records[0]).toMatchObject({ status: "draft", bodySource: builtin.bodySource });
        wrapper.unmount();
    });
});

describe("API request probe · task-1206", () => {
    it("用所选连接真发一次，并四项回显（原始状态 / 首 200 字节 / 耗时）", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        await wrapper.get('[data-testid="api-request-probe-run"]').trigger("click");
        await flushPromises();
        expect(vi.mocked(probeTemplate)).toHaveBeenCalledTimes(1);
        const sent = vi.mocked(probeTemplate).mock.calls[0]![0];
        expect(sent).toMatchObject({
            apiTypeId: builtin.apiTypeId,
            apiTypeVersion: 1,
            connectionId: "conn-1",
            model: "mimo-v2.6-flash",
        });
        // 编辑器首次挂载会格式化原文（JsonFieldEditor seedOnce），所以按语义比而不是按字节比。
        expect(JSON.parse(sent.bodySource)).toEqual(JSON.parse(builtin.bodySource));
        const result = wrapper.get('[data-testid="api-request-probe-result"]').text();
        expect(result).toContain("200");
        expect(result).toContain("812 ms");
        expect(result).toContain(i18n.global.t("settings.apiRequest.probeOk"));
        expect(wrapper.get('[data-testid="api-request-probe-body"]').text()).toContain(
            '"chatcmpl-1"',
        );
        wrapper.unmount();
    });

    it("频控拒绝显示专用文案，不把 429 说成供应商失败", async () => {
        vi.mocked(probeTemplate).mockRejectedValueOnce(
            Object.assign(new Error("rate limited"), {
                code: "TEMPLATE_PROBE_RATE_LIMITED",
                detail: "Wait 10s",
            }),
        );
        const wrapper = mountPanel();
        await flushPromises();
        await wrapper.get('[data-testid="api-request-probe-run"]').trigger("click");
        await flushPromises();
        expect(wrapper.get('[data-testid="api-request-probe-error"]').text()).toBe(
            i18n.global.t("settings.apiRequest.probeRateLimited"),
        );
        expect(wrapper.find('[data-testid="api-request-probe-result"]').exists()).toBe(false);
        wrapper.unmount();
    });
});
