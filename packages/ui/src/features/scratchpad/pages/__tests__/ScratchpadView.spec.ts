import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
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

async function mountView(): Promise<VueWrapper> {
    const wrapper = mount(ScratchpadView, { global: { plugins: [i18n] } });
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
});

describe("ScratchpadView", () => {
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
