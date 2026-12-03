import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { nextTick, reactive } from "vue";
import ScratchpadView from "../ScratchpadView.vue";
import { i18n } from "../../../../i18n";

const routeState = vi.hoisted(() => ({
    params: { workspaceId: "workspace-a" } as Record<string, string | undefined>,
    query: {} as Record<string, string>,
}));

const requestMock = vi.hoisted(() => vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>());
function workspaceOf(location: unknown): string | null {
    const match = /^\/workbench\/([^/]+)\/scratchpad$/u.exec(String(location));
    return match ? decodeURIComponent(match[1]) : null;
}

const routerMock = vi.hoisted(() => ({
    push: vi.fn<(location: unknown) => Promise<void>>(),
    replace: vi.fn<(location: unknown) => Promise<void>>(),
}));

routerMock.replace.mockImplementation(async (location: unknown) => {
    const next = workspaceOf(location);
    if (next) routeState.params.workspaceId = next;
});

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<(location: unknown) => Promise<void>>(),
        replace: vi.fn<(location: unknown) => Promise<void>>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    useRoute: () => routeState,
    useRouter: () => routerMock,
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof import("../../../../composables/api")>();
    return {
        ...actual,
        request: requestMock,
    };
});

const NOTE_A = {
    id: "note-a",
    ownerPrincipalId: "owner-a",
    workspaceId: "workspace-a",
    scope: "private" as const,
    title: "Alpha note",
    body: "Alpha body",
    refs: [] as Array<{ kind: "task"; id: string }>,
    revision: 1,
    expiresAt: "2027-01-01T00:00:00Z",
    createdAt: "2026-12-01T00:00:00Z",
    updatedAt: "2026-12-01T00:00:00Z",
};

const NOTE_B = { ...NOTE_A, id: "note-b", title: "Beta note", body: "Beta body" };

function noteList(notes: Array<typeof NOTE_A>) {
    return { notes };
}

let wrappers: VueWrapper[] = [];

async function mountView(): Promise<VueWrapper> {
    const wrapper = mount(ScratchpadView, { global: { plugins: [i18n] } });
    wrappers.push(wrapper);
    await flushPromises();
    return wrapper;
}

async function setWorkspace(value: string): Promise<void> {
    routeState.params.workspaceId = value;
    await nextTick();
    await flushPromises();
}

beforeEach(() => {
    routeState.params = reactive({ workspaceId: "workspace-a" });
    requestMock.mockReset();
    routerMock.push.mockReset();
    routerMock.replace.mockReset();
    routerMock.replace.mockImplementation(async (location: unknown) => {
        const next = workspaceOf(location);
        if (next) routeState.params.workspaceId = next;
    });
});

afterEach(() => {
    for (const wrapper of wrappers) wrapper.unmount();
    wrappers = [];
});

describe("ScratchpadView", () => {
    it("creates a private note and adds it to the list", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        requestMock.mockResolvedValueOnce({ ...NOTE_B, id: "note-new" });
        await wrapper.get('[data-testid="scratchpad-new"]').trigger("click");
        await wrapper.get('[data-testid="scratchpad-title"]').setValue("New title");
        await wrapper.get('[data-testid="scratchpad-body"]').setValue("New body");
        await wrapper.get('[data-testid="scratchpad-save"]').trigger("submit");
        await flushPromises();

        const createCall = requestMock.mock.calls.find(
            ([path, options]) => path === "/scratchpad" && options?.method === "POST",
        );
        expect(createCall).toBeDefined();
        expect(JSON.parse(String(createCall?.[1]?.body))).toEqual({
            title: "New title",
            body: "New body",
            refs: [],
        });
        expect(wrapper.text()).toContain("Beta note");
    });

    it("searches notes and shows the failure state", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        requestMock.mockRejectedValueOnce(new Error("search down"));
        await wrapper.get('[data-testid="scratchpad-search"]').setValue("beta");
        await wrapper.get("form[role='search']").trigger("submit");
        await flushPromises();

        expect(wrapper.get("[role='alert']").text()).toContain("搜索便签失败");
        expect(requestMock).toHaveBeenLastCalledWith(
            "/scratchpad/search?q=beta",
            expect.objectContaining({ headers: { "X-Workspace-Id": "workspace-a" } }),
        );
    });

    it("keeps the note when a workspace switch is rejected", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-body"]').setValue("Unsaved body");
        await setWorkspace("workspace-b");

        expect(wrapper.find('[data-testid="scratchpad-discard-confirmation"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="scratchpad-body"]').element).toHaveProperty(
            "value",
            "Unsaved body",
        );
        expect(requestMock).toHaveBeenCalledTimes(1);

        await wrapper
            .get('[data-testid="scratchpad-discard-confirmation"]')
            .findAll("button")[0]
            .trigger("click");
        routeState.params.workspaceId = "workspace-a";
        await flushPromises();
        expect(wrapper.find('[data-testid="scratchpad-discard-confirmation"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="scratchpad-body"]').element).toHaveProperty(
            "value",
            "Unsaved body",
        );
        expect(routerMock.replace).toHaveBeenCalledWith("/workbench/workspace-a/scratchpad");
    });

    it("loads the next workspace only after the unsaved draft is discarded", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-body"]').setValue("Unsaved body");
        await setWorkspace("workspace-b");

        requestMock.mockResolvedValueOnce(noteList([NOTE_B]));
        const buttons = wrapper
            .get('[data-testid="scratchpad-discard-confirmation"]')
            .findAll("button");
        await buttons[1].trigger("click");
        await flushPromises();

        expect(routerMock.push).toHaveBeenCalledWith("/workbench/workspace-b/scratchpad");
        expect(requestMock).toHaveBeenLastCalledWith(
            "/scratchpad",
            expect.objectContaining({ headers: { "X-Workspace-Id": "workspace-b" } }),
        );
        expect(wrapper.text()).toContain("Beta note");
    });

    it("requires a second delete click before removing the note", async () => {
        requestMock.mockResolvedValueOnce(noteList([NOTE_A]));
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-delete"]').trigger("click");
        expect(wrapper.get('[data-testid="scratchpad-delete"]').text()).toContain("再次选择删除以确认");
        expect(requestMock).toHaveBeenCalledTimes(1);

        requestMock.mockResolvedValueOnce(undefined);
        await wrapper.get('[data-testid="scratchpad-delete"]').trigger("click");
        await flushPromises();

        expect(requestMock).toHaveBeenLastCalledWith(
            "/scratchpad/note-a",
            expect.objectContaining({
                method: "DELETE",
                headers: { "X-Workspace-Id": "workspace-a" },
            }),
        );
        expect(wrapper.text()).not.toContain("Alpha note");
    });
});
