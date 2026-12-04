import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { defineComponent, h } from "vue";
import { RouterView, createMemoryHistory, createRouter, type Router } from "vue-router";
import ScratchpadView from "../ScratchpadView.vue";
import { i18n } from "../../../../i18n";
import type * as ApiModule from "../../../../composables/api";

const requestMock = vi.hoisted(() =>
    vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
);

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof ApiModule>();
    return {
        ...actual,
        request: requestMock,
    };
});

const NOTE_A = {
    id: "note-a",
    ownerPrincipalId: "owner-a",
    homeScope: "instance" as const,
    contextWorkspaceId: "workspace-a",
    scope: "private" as const,
    title: "Alpha note",
    body: "Alpha body",
    refs: [] as Array<{ kind: "task"; id: string }>,
    revision: 1,
    ttlDays: 7,
    expiresAt: "2027-01-01T00:00:00Z",
    createdAt: "2026-12-01T00:00:00Z",
    updatedAt: "2026-12-01T00:00:00Z",
};

const NOTE_B = {
    ...NOTE_A,
    id: "note-b",
    contextWorkspaceId: "workspace-b",
    title: "Beta note",
    body: "Beta body",
};

function noteList(notes: Array<typeof NOTE_A>) {
    return { notes };
}

let wrappers: VueWrapper[] = [];
let router: Router;

const RouterHost = defineComponent({
    name: "ScratchpadRouterHost",
    setup: () => () =>
        h("div", [
            h(RouterView),
            h(
                "button",
                {
                    "data-testid": "go-mcp",
                    onClick: () => {
                        void router.push("/resources/mcp");
                    },
                },
                "MCP",
            ),
        ]),
});

async function mountView(): Promise<VueWrapper> {
    router = createRouter({
        history: createMemoryHistory(),
        routes: [
            { path: "/resources/scratchpad", component: ScratchpadView },
            {
                path: "/resources/mcp",
                component: defineComponent({
                    name: "McpDestination",
                    setup: () => () => h("div", { "data-testid": "mcp-route" }, "MCP"),
                }),
            },
        ],
    });
    await router.push("/resources/scratchpad");
    await router.isReady();
    const wrapper = mount(RouterHost, {
        attachTo: document.body,
        global: { plugins: [i18n, router] },
    });
    wrappers.push(wrapper);
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    requestMock.mockReset();
});

afterEach(() => {
    for (const wrapper of wrappers) wrapper.unmount();
    wrappers = [];
    vi.restoreAllMocks();
    document.body.innerHTML = "";
});

describe("ScratchpadView", () => {
    it("names the preferred-panel toggle with the visible action copy", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        expect(
            wrapper.get('[data-testid="scratchpad-prefer-panel"]').attributes("aria-label"),
        ).toBe(i18n.global.t("workspaceNav.scratchpadPage.openInNewSessions"));
    });

    it("shows the owner's notes from multiple workspace contexts", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A, NOTE_B]));

        const wrapper = await mountView();

        expect(wrapper.text()).toContain("Alpha note");
        expect(wrapper.text()).toContain("Beta note");
        expect(requestMock).toHaveBeenCalledWith("/scratchpad/notes");
    });

    it("creates an instance-owned private note without a workspace header", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        requestMock.mockResolvedValueOnce({ ...NOTE_B, id: "note-new" });
        await wrapper.get('[data-testid="scratchpad-new"]').trigger("click");
        await wrapper.get('[data-testid="scratchpad-title"]').setValue("New title");
        await wrapper.get('[data-testid="scratchpad-body"]').setValue("New body");
        await wrapper.get('[data-testid="scratchpad-save"]').trigger("submit");
        await flushPromises();

        expect(requestMock).toHaveBeenCalledWith(
            "/scratchpad/notes",
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({
                    title: "New title",
                    body: "New body",
                    refs: [],
                    ttlDays: 7,
                }),
            }),
        );
        expect(wrapper.text()).toContain("Beta note");
    });

    it("searches through the notes collection and shows the failure state", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        requestMock.mockRejectedValueOnce(new Error("search down"));
        await wrapper.get('[data-testid="scratchpad-search"]').setValue("beta");
        await wrapper.get("form[role='search']").trigger("submit");
        await flushPromises();

        expect(wrapper.get("[role='alert']").text()).toContain("搜索便签失败");
        expect(requestMock).toHaveBeenLastCalledWith("/scratchpad/notes?q=beta");
    });

    it("confirms before discarding an unsaved note when selecting another", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A, NOTE_B]));
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-body"]').setValue("Unsaved body");
        await wrapper.get('[data-testid="scratchpad-note-note-b"]').trigger("click");

        const confirmation = wrapper.get('[data-testid="scratchpad-discard-confirmation"]');
        expect(confirmation.exists()).toBe(true);
        expect(wrapper.get('[data-testid="scratchpad-body"]').element).toHaveProperty(
            "value",
            "Unsaved body",
        );

        await confirmation.findAll("button")[1].trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="scratchpad-discard-confirmation"]').exists()).toBe(
            false,
        );
        expect(wrapper.get('[data-testid="scratchpad-body"]').element).toHaveProperty(
            "value",
            "Beta body",
        );
    });

    it("confirms before leaving for another resource module and preserves the draft on cancel", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-title"]').setValue("Unsaved title");
        await wrapper.get('[data-testid="go-mcp"]').trigger("click");
        await flushPromises();

        expect(router.currentRoute.value.fullPath).toBe("/resources/scratchpad");
        const confirmation = wrapper.get('[data-testid="scratchpad-leave-confirm"]');
        expect(confirmation.text()).toContain("当前便签有未保存修改。");

        await wrapper.get('[data-testid="scratchpad-leave-keep"]').trigger("click");
        await flushPromises();

        expect(router.currentRoute.value.fullPath).toBe("/resources/scratchpad");
        expect(wrapper.get('[data-testid="scratchpad-title"]').element).toHaveProperty(
            "value",
            "Unsaved title",
        );
        expect(wrapper.find('[data-testid="scratchpad-leave-confirm"]').exists()).toBe(false);

        await wrapper.get('[data-testid="go-mcp"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="scratchpad-leave-confirm"]').exists()).toBe(true);

        await wrapper.get('[data-testid="scratchpad-leave-discard"]').trigger("click");
        await flushPromises();

        expect(router.currentRoute.value.fullPath).toBe("/resources/mcp");
        expect(wrapper.find('[data-testid="mcp-route"]').exists()).toBe(true);
    });

    it("clears the leave guard after the note is saved", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-title"]').setValue("Saved title");
        requestMock.mockResolvedValueOnce({
            ...NOTE_A,
            title: "Saved title",
            revision: 2,
        });
        await wrapper.get('[data-testid="scratchpad-editor"]').trigger("submit");
        await flushPromises();

        expect(wrapper.text()).toContain("已保存");
        await wrapper.get('[data-testid="go-mcp"]').trigger("click");
        await flushPromises();

        expect(router.currentRoute.value.fullPath).toBe("/resources/mcp");
        expect(wrapper.find('[data-testid="scratchpad-leave-confirm"]').exists()).toBe(false);
    });

    it("registers beforeunload only while the note has unsaved changes", async () => {
        const addSpy = vi.spyOn(window, "addEventListener");
        const removeSpy = vi.spyOn(window, "removeEventListener");
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-title"]').setValue("Unsaved title");
        await flushPromises();
        expect(addSpy.mock.calls.filter(([name]) => name === "beforeunload")).toHaveLength(1);

        await wrapper.get('[data-testid="scratchpad-title"]').setValue(NOTE_A.title);
        await flushPromises();
        expect(
            removeSpy.mock.calls.filter(([name]) => name === "beforeunload").length,
        ).toBeGreaterThanOrEqual(1);
    });

    it("requires a second delete click before removing the note", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-delete"]').trigger("click");
        expect(wrapper.get('[data-testid="scratchpad-delete"]').text()).toContain(
            "再次选择删除以确认",
        );
        expect(requestMock).toHaveBeenCalledTimes(1);

        requestMock.mockResolvedValueOnce(undefined);
        await wrapper.get('[data-testid="scratchpad-delete"]').trigger("click");
        await flushPromises();

        expect(requestMock).toHaveBeenLastCalledWith(
            "/scratchpad/notes/note-a",
            expect.objectContaining({ method: "DELETE" }),
        );
        expect(wrapper.text()).not.toContain("Alpha note");
    });
});
