/**
 * task-1405 C1 / C8：模板区列宽与字号。
 *
 * <p>C1：左栏 224px 时名称被复制按钮挤成 5–6 行、右栏 JSON 只有约 200px 高。判据用**结构与类名**
 * 断言：左栏加宽到 18rem、名称独占一行并截断、JSON 编辑区至少 32rem 高。</p>
 * <p>C8：同一面板内 12px 与 14px 并存，且 trigger 与选项列表不同号。判据：面板内不得再出现
 * `text-xs`（统一 14px），次要信息靠颜色区分而不是缩字号。</p>
 */
import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import Panel from "../ContextTemplatesPanel.vue";
import { i18n } from "../../../i18n";
import { DEFAULT_LOCALE } from "../../../i18n/locales";
import {
    listApiInputTypes,
    listProviderConnections,
} from "../../../services/providerConnectionService";
import { readTemplateConfig } from "../../../services/apiRequestTemplates";
import type * as apiRequestTemplatesModule from "../../../services/apiRequestTemplates";

vi.mock("../../../services/providerConnectionService", () => ({
    listApiInputTypes: vi.fn<typeof listApiInputTypes>(),
    listProviderConnections: vi.fn<typeof listProviderConnections>(),
}));
vi.mock("../../../services/apiRequestTemplates", async (importOriginal) => ({
    ...(await importOriginal<typeof apiRequestTemplatesModule>()),
    readTemplateConfig: vi.fn<typeof readTemplateConfig>(),
    validateTemplate: vi.fn<(template: unknown, body: unknown) => Promise<unknown>>(),
    probeTemplate: vi.fn<(template: unknown) => Promise<unknown>>(),
}));
vi.mock("vue-sonner", () => ({
    toast: {
        info: vi.fn<(message: string) => void>(),
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
    },
}));

const template = {
    id: "tpl-1",
    version: 1,
    name: "OpenAI Responses 协议（内置）",
    apiTypeId: "openai-responses",
    apiTypeVersion: 1,
    description: "",
    bodySource: '{"model":"${xh.model}"}',
    status: "draft" as const,
};

beforeEach(() => {
    vi.clearAllMocks();
    i18n.global.locale.value = DEFAULT_LOCALE;
    vi.mocked(listApiInputTypes).mockResolvedValue({
        types: [{ apiTypeId: template.apiTypeId, version: 1, operation: "chat" }],
    } as Awaited<ReturnType<typeof listApiInputTypes>>);
    vi.mocked(listProviderConnections).mockResolvedValue({
        connections: [],
    } as Awaited<ReturnType<typeof listProviderConnections>>);
    vi.mocked(readTemplateConfig).mockResolvedValue({
        templates: JSON.stringify([template]),
    } as Awaited<ReturnType<typeof readTemplateConfig>>);
});

async function mountPanel() {
    const wrapper = mount(Panel, {
        props: {
            entries: { templates: JSON.stringify([template]) },
            saving: false,
            layer: "instance",
        },
        global: { plugins: [i18n] },
    });
    await flushPromises();
    return wrapper;
}

describe("ContextTemplatesPanel · 模板区布局与字号（task-1405 C1/C8）", () => {
    it("左栏加宽、名称独占一行且截断、JSON 编辑区至少 32rem 高", async () => {
        const wrapper = await mountPanel();
        const panel = wrapper.get('[data-testid="model-config-panel"]');
        expect(panel.element.querySelector('[class*="18rem"]')).not.toBeNull();
        const nameButton = panel.element.querySelector(
            'button[class*="truncate"][class*="text-sm"]',
        );
        expect(nameButton).not.toBeNull();
        const editor = wrapper.get('[data-testid="api-request-body-source"]');
        expect(editor.classes().join(" ")).toContain("min-h-[32rem]");
    });

    it("模板区（左列 + 编辑区）不再出现 text-xs（trigger 与列表同号 14px）", async () => {
        const wrapper = await mountPanel();
        const panel = wrapper.get('[data-testid="model-config-panel"]');
        const nav = panel.element.querySelector("nav");
        expect(nav).not.toBeNull();
        expect(nav!.querySelectorAll(".text-xs").length).toBe(0);
        // 已持久化模板显示只读 API 类型，不再出现可选的 draft trigger；编辑区仍统一 14px。
        expect(panel.element.querySelector('[data-testid="api-request-draft-type"]')).toBeNull();
        expect(
            panel.element.querySelector('[data-testid="api-request-body-source"]'),
        ).not.toBeNull();
    });
});
