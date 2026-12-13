import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { defineComponent, reactive } from "vue";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "@/i18n";
import { useAuthStore } from "@/stores/auth";
import WorkspaceMembersView from "../WorkspaceMembersView.vue";
import type * as vueRouterModule from "vue-router";

vi.mock("vue-router", async (importOriginal) => ({
    ...(await importOriginal<typeof vueRouterModule>()),
    useRoute: () => ({ params: { workspaceId: "ws1" }, query: {} }),
    useRouter: () => ({ push: vi.fn<() => void>(), replace: vi.fn<() => void>() }),
    RouterLink: { template: "<a><slot /></a>" },
}));
const AgentsPanel = defineComponent({
    setup(_props, { expose }) {
        expose({
            panel: reactive({
                agents: [
                    {
                        principalId: "a1",
                        name: "Agent",
                        capSource: "explicit",
                        bound: true,
                        createdAt: "2026-01-02T03:04:05Z",
                    },
                    {
                        principalId: "a2",
                        name: "Agent 2",
                        capSource: "baseline",
                        bound: true,
                        createdAt: "2026-01-02T03:04:05Z",
                    },
                ],
                loading: false,
                canManageWorkspaceAgents: false,
            }),
        });
        return () => null;
    },
});
describe("WorkspaceMembersView grant source", () => {
    beforeEach(() => {
        localStorage.setItem("xihe-token", "test-token");
        setActivePinia(createPinia());
        const auth = useAuthStore();
        auth.user = {
            id: "u1",
            capabilities: {
                isInstanceAdmin: false,
                isInstanceSuper: false,
                workspaceAdminOf: ["ws1"],
            },
        } as never;
        auth.workspace = { id: "ws1", name: "Workspace", workspaceRole: "OWNER" } as never;
        vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
            const url =
                typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
            const body = url.endsWith("/workspaces/ws1/members")
                ? [
                      {
                          userId: "u1",
                          username: "owner",
                          role: "OWNER",
                          createdAt: "2026-01-02T03:04:05Z",
                      },
                      {
                          userId: "u2",
                          username: "editor",
                          role: "EDITOR",
                          createdAt: "2026-01-02T03:04:05Z",
                      },
                  ]
                : {};
            return Promise.resolve(new Response(JSON.stringify(body), { status: 200 }));
        });
    });
    it("shows agent grant sources without exposing human role edits", async () => {
        const wrapper = mount(WorkspaceMembersView, {
            global: { plugins: [i18n], stubs: { WorkspaceAgentsPanel: AgentsPanel } },
        });
        await flushPromises();
        const rows = wrapper.findAll('[data-testid="ws-members-row"]');
        expect(rows).toHaveLength(2);
        expect(wrapper.text()).toContain(i18n.global.t("workspace.membersColRole"));
        for (const row of rows.slice(0, 2)) {
            expect(row.text()).toContain("—");
            expect(row.find('[data-slot="select-trigger"]').exists()).toBe(false);
            expect(row.find('[data-testid^="ws-members-role-"]').exists()).toBe(false);
        }
        expect(wrapper.get('[data-testid="workspace-agent-a1"]').text()).toContain(
            i18n.global.t("workspace.agentCapExplicit"),
        );
        expect(wrapper.get('[data-testid="workspace-agent-a2"]').text()).toContain(
            i18n.global.t("workspace.agentCapInherit"),
        );
        expect(
            rows[0].get('[data-testid="ws-members-remove-u1"]').attributes("disabled"),
        ).toBeDefined();
        wrapper.unmount();
    });
});
