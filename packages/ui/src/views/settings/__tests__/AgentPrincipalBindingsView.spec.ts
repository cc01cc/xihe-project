import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type * as apiModule from "../../../composables/api";
import { api } from "../../../composables/api";
import { i18n } from "../../../i18n";
import { SETTINGS_TRAIL_KEY } from "../../../components/settings/settingsTrail";
import { listInstanceAgents } from "../../../services/instanceResources";
import type * as instanceResourcesModule from "../../../services/instanceResources";
import AgentPrincipalBindingsView from "../AgentPrincipalBindingsView.vue";

/**
 * task-153 S1：绑定整页的宿主判据。
 *
 * <p>本页只做三件事，因此只钉这三件：</p>
 * <ol>
 *   <li>**面包屑四段**的第三段是真名 / 无读面时回落成 principalId（卡面 H7 ③ + H11）；
 *       trail 的渲染在 `SettingsLayerHeader.spec.ts` 另有用例钉住，这里断言本页交给外框的
 *       payload 本身（含第二段的同层向上链接）。</li>
 *   <li>**名称缺口措辞红线**：只写「暂未提供名称」，不得写「不存在 / 加载失败 / 无权限」——</li>
 *   <li>**卸载清 setter**：跳到别的设置页时不能残留上一个主体名。</li>
 * </ol>
 */

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            listAgentPrincipals: vi.fn<typeof apiModule.api.listAgentPrincipals>(),
            getSelfPermissions: vi.fn<typeof apiModule.api.getSelfPermissions>(),
            listWorkspaces: vi.fn<typeof apiModule.api.listWorkspaces>(),
            getWorkspaceAgents: vi.fn<typeof apiModule.api.getWorkspaceAgents>(),
        },
    };
});

vi.mock("../../../services/instanceResources", async (importOriginal) => {
    const actual = await importOriginal<typeof instanceResourcesModule>();
    return {
        ...actual,
        listInstanceAgents: vi.fn<typeof actual.listInstanceAgents>(),
    };
});

const mockedApi = vi.mocked(api, true);
const mockedInstanceAgents = vi.mocked(listInstanceAgents);

function mountView(principalId = "p-1") {
    const setTrail = vi.fn<(trail: unknown) => void>();
    const wrapper = mount(AgentPrincipalBindingsView, {
        props: { id: principalId },
        global: {
            plugins: [i18n],
            provide: { [SETTINGS_TRAIL_KEY as symbol]: setTrail },
        },
    });
    return { wrapper, setTrail };
}

beforeEach(() => {
    vi.clearAllMocks();
    mockedApi.listAgentPrincipals.mockResolvedValue([]);
    mockedApi.getSelfPermissions.mockResolvedValue({
        userId: "u-1",
        instanceCapabilities: [],
        instancePermissions: [],
        workspaces: [],
    });
    mockedApi.listWorkspaces.mockResolvedValue([]);
    mockedApi.getWorkspaceAgents.mockResolvedValue([]);
    mockedInstanceAgents.mockResolvedValue({ agents: [], count: 0 });
});

describe("AgentPrincipalBindingsView（task-153 S1）", () => {
    it("面包屑：第二段链回实例级列表页，第三段是主体名，末段是「绑定」", async () => {
        mockedApi.listAgentPrincipals.mockResolvedValue([{ principalId: "p-1", name: "Coder" }]);

        const { wrapper, setTrail } = mountView();
        await flushPromises();

        const last = setTrail.mock.calls.at(-1)?.[0] as Array<{ label: string; to?: string }>;
        expect(last).toHaveLength(3);
        expect(last[0]).toEqual({ label: "智能体主体", to: "/settings/instance/agent-principals" });
        expect(last[1]!.label).toBe("Coder");
        expect(last[2]!.label).toBe("绑定");
        // 末段不可点（aria-current 由外框的 BreadcrumbPage 提供）。
        expect(last[2]!.to).toBeUndefined();
        expect(wrapper.find('[data-testid="agent-bindings-subject-name"]').text()).toBe("Coder");
        expect(wrapper.find('[data-testid="agent-bindings-name-unavailable"]').exists()).toBe(
            false,
        );
    });

    it("无单条读面 ⇒ 回落 principalId + 「暂未提供名称」，不写不存在/加载失败/无权限", async () => {
        mockedApi.listAgentPrincipals.mockResolvedValue([]);

        const { wrapper, setTrail } = mountView("p-404");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-bindings-subject-name"]').text()).toBe("p-404");
        expect(wrapper.find('[data-testid="agent-bindings-name-unavailable"]').text()).toBe(
            // task-1011 去术语化后真值 = agentBindings.ts:28（「读面」属内部术语）。
            "暂未提供名称",
        );
        const text = wrapper.text();
        for (const forbidden of ["不存在", "加载失败", "无权限"]) {
            expect(text).not.toContain(forbidden);
        }
        const last = setTrail.mock.calls.at(-1)?.[0] as Array<{ label: string }>;
        expect(last[1]!.label).toBe("p-404");
    });

    it("读面抛错也回落 principalId（不把故障写成结论）", async () => {
        mockedApi.listAgentPrincipals.mockRejectedValue(new Error("boom"));

        const { wrapper } = mountView("p-err");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-bindings-subject-name"]').text()).toBe("p-err");
        expect(wrapper.find('[data-testid="agent-bindings-name-unavailable"]').exists()).toBe(true);
    });

    it("卸载清 setter：不残留上一个主体名", async () => {
        const { wrapper, setTrail } = mountView();
        await flushPromises();
        expect(setTrail.mock.calls.at(-1)?.[0]).not.toBeNull();

        wrapper.unmount();
        expect(setTrail.mock.calls.at(-1)?.[0]).toBeNull();
    });

    it("工作区绑定面板挂在页面里（整页宿主，不是抽屉）", async () => {
        const { wrapper } = mountView();
        await flushPromises();
        expect(wrapper.find('[data-testid="agent-bindings-panel"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-agent-principal-bindings"]').exists()).toBe(
            true,
        );
    });

    /**
     * task-1168（裁定 a，D-1540 ①）：实例层主体不参与工作区绑定。
     *
     * <p>反证形状：同一个 id 只要出现在实例层列表（`listInstancePrincipals()` 只回
     * `isInstanceOwned()` 行），写面板就**必须**消失 —— 这条断言在改前是红的（深链能写）。</p>
     */
    it("实例层主体：只渲染只读说明，不挂写面板与委派会话表", async () => {
        mockedInstanceAgents.mockResolvedValue({
            agents: [
                {
                    id: "p-1",
                    name: "Coder",
                    templateName: null,
                    modelProvider: null,
                    modelName: null,
                    allowedModels: null,
                    createdAt: null,
                    disabled: false,
                    states: {},
                    hooks: null,
                    contextPolicy: null,
                    delegationPolicy: null,
                    systemPrompt: null,
                },
            ],
            count: 1,
        } as unknown as Awaited<ReturnType<typeof listInstanceAgents>>);

        const { wrapper } = mountView();
        await flushPromises();

        const notice = wrapper.get('[data-testid="agent-bindings-instance-readonly"]');
        expect(notice.text()).toContain("实例层主体不参与工作区绑定");
        expect(wrapper.find('[data-testid="agent-bindings-panel"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-bindings-principal-sessions"]').exists()).toBe(
            false,
        );
    });
});
