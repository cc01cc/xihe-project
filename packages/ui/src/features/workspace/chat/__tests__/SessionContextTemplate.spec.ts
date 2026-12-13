import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { flushPromises, mount } from "@vue/test-utils";
import { reactive } from "vue";
import Panel from "../components/SessionContextTemplate.vue";
import { request, type ApiSession } from "../../../../composables/api";
import { listVisibleTemplates } from "../../../../services/apiRequestTemplates";
import { listProviderConnections } from "../../../../services/providerConnectionService";
import { setSelectValue } from "../../../../test-utils/select";
import type * as apiRequestTemplatesModule from "../../../../services/apiRequestTemplates";

const state = reactive({
    sessions: [
        { id: "a", updatedAt: "1" },
        { id: "b", updatedAt: "1" },
    ],
});
vi.mock("../../../../stores/session", () => ({ useSessionStore: () => state }));
vi.mock("../../../../composables/api", () => ({ request: vi.fn<typeof request>() }));
vi.mock("../../../../services/apiRequestTemplates", async (original) => ({
    ...(await original<typeof apiRequestTemplatesModule>()),
    listVisibleTemplates: vi.fn<typeof listVisibleTemplates>(),
}));
vi.mock("../../../../services/providerConnectionService", () => ({
    listProviderConnections: vi.fn<typeof listProviderConnections>(),
}));
// 夹具文案取自 `src/i18n/messages/` 的真实 zh-Hans 值：mock 的 `t` 若原样回显键名，
// 渲染结果里就会出现裸键（护栏判红）。带 `{name}` 插值的键沿用「键:参数」形态。
const copy = vi.hoisted(() => ({
    "chat.contextTemplateLabel": "模板",
    "chat.contextTemplateFollowDefault": "模板：跟随连接默认",
}));

vi.mock("vue-i18n", () => ({
    useI18n: () => ({
        t: (key: string, params?: Record<string, unknown>) =>
            (copy as Record<string, string>)[key] ??
            (params?.name ? `${key}:${String(params.name)}` : key),
    }),
}));
vi.mock("vue-sonner", () => ({ toast: { success: vi.fn<(message: string) => void>() } }));

const option = {
    layer: "user" as const,
    templateId: "template",
    version: 1,
    name: "Template",
    apiTypeId: "openai-chat-completions",
    apiTypeVersion: 1,
};
const newTemplateOption = {
    ...option,
    templateId: "new-template",
    name: "new-template",
};
function session(id: string, templateId = "template"): ApiSession {
    return {
        id,
        workspaceId: "workspace",
        providerConnectionId: "connection",
        contextTemplateLayer: "user",
        contextTemplateId: templateId,
        contextTemplateVersion: 1,
    } as ApiSession;
}
beforeEach(() => {
    // the panel resolves the template connection via the config store.
    setActivePinia(createPinia());
    vi.clearAllMocks();
    state.sessions = [
        { id: "a", updatedAt: "1" },
        { id: "b", updatedAt: "1" },
    ];
    vi.mocked(listVisibleTemplates).mockResolvedValue([option, newTemplateOption]);
    vi.mocked(listProviderConnections).mockResolvedValue({
        connections: [
            { id: "connection", revision: 1, apiTypeId: option.apiTypeId, apiTypeVersion: 1 },
        ],
    } as Awaited<ReturnType<typeof listProviderConnections>>);
    vi.mocked(request).mockImplementation(async (path) => session(path.endsWith("/b") ? "b" : "a"));
});
describe("Session template identity", () => {
    it("clears and disables old options while the next Session loads", async () => {
        const wrapper = mount(Panel, { props: { sessionId: "a" } });
        await flushPromises();
        let finish!: (value: ApiSession) => void;
        vi.mocked(request).mockReturnValueOnce(
            new Promise((resolve) => {
                finish = resolve;
            }),
        );
        await wrapper.setProps({ sessionId: "b" });
        expect(
            wrapper.get('[data-testid="session-context-template-select"]').attributes("disabled"),
        ).toBeDefined();
        await setSelectValue(
            wrapper,
            '[data-testid="session-context-template-select"]',
            "user:template:1",
        );
        expect(
            vi.mocked(request).mock.calls.some(([, options]) => options?.method === "PATCH"),
        ).toBe(false);
        finish(session("b"));
        await flushPromises();
        expect(
            wrapper.get('[data-testid="session-context-template-select"]').attributes("disabled"),
        ).toBeUndefined();
        wrapper.unmount();
    });

    it("ignores an older response for the same Session after its update generation changes", async () => {
        const pending: Array<(value: ApiSession) => void> = [];
        vi.mocked(request).mockImplementation(
            () =>
                new Promise((resolve) => {
                    pending.push(resolve);
                }),
        );
        const wrapper = mount(Panel, { props: { sessionId: "a" } });
        state.sessions[0]!.updatedAt = "2";
        await flushPromises();
        expect(pending).toHaveLength(2);
        pending[1]!(session("a", "new-template"));
        await flushPromises();
        pending[0]!(session("a", "old-template"));
        await flushPromises();
        expect(
            wrapper.get('[data-testid="session-context-template-select"]').attributes("title"),
        ).toContain("new-template");
        const emittedSummaries = wrapper.emitted("update:summary") ?? [],
            lastSummary = emittedSummaries.slice(-1)[0]?.[0] as
                | { label: string | null }
                | undefined;
        expect(lastSummary?.label).toContain("new-template");
        wrapper.unmount();
    });
});

// the chat summary keeps this component as a data adapter after the
// control itself moved into the dock panel.
describe("Session template summary adapter", () => {
    it("resolves and emits the projection without rendering the select", async () => {
        const wrapper = mount(Panel, { props: { sessionId: "a", summaryOnly: true } });
        await flushPromises();

        expect(wrapper.find('[data-testid="session-context-template-select"]').exists()).toBe(
            false,
        );
        const summaries = wrapper.emitted("update:summary") ?? [],
            last = summaries.slice(-1)[0]?.[0] as
                | { label: string | null; failed: boolean }
                | undefined;
        expect(last?.label).toContain("Template");
        expect(last?.failed).toBe(false);
        wrapper.unmount();
    });
});
