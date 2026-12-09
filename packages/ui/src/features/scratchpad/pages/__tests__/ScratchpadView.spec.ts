import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { defineComponent, h } from "vue";
import { RouterView, createMemoryHistory, createRouter, type Router } from "vue-router";
import ScratchpadView from "../ScratchpadView.vue";
import { i18n } from "../../../../i18n";
import type * as ApiModule from "../../../../composables/api";
import type { NotebookExport, NotebookMetadata } from "../../lib/notebookWire";

const requestMock = vi.hoisted(() =>
    vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
);

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof ApiModule>();
    return { ...actual, request: requestMock };
});

const BASE: NotebookMetadata = {
    id: "notebook-a",
    containerId: "container-a",
    title: "Alpha",
    ownerPrincipalType: "user" as const,
    ownerPrincipalId: "owner-a",
    homeScope: "instance" as const,
    revision: 3,
    ttlDays: 7,
    expiresAt: "2027-01-01T00:00:00Z",
    archivedAt: null,
    createdAt: "2026-12-01T00:00:00Z",
    updatedAt: "2026-12-02T00:00:00Z",
    stats: {
        lines: 2,
        nonEmptyLines: 2,
        paragraphs: 1,
        codePoints: 15,
        utf8Bytes: 15,
    },
    readable: true,
};

const NOTEBOOK: NotebookExport = {
    ...BASE,
    bodyMarkdown: "Alpha line\nBeta line\n",
    source: "notebook.export",
};
const ARCHIVED: NotebookMetadata = {
    ...BASE,
    id: "notebook-b",
    title: "Archived",
    archivedAt: "2026-12-08T00:00:00Z",
    readable: false,
};

function list(notebooks: NotebookMetadata[] = [BASE]) {
    return {
        containerId: "container-a",
        ownerPrincipalType: "user",
        ownerPrincipalId: "owner-a",
        homeScope: "instance",
        notebooks,
    };
}

let wrappers: VueWrapper[] = [];
let router: Router;

const RouterHost = defineComponent({
    name: "ScratchpadRouterHost",
    setup: () => () => h(RouterView),
});

async function mountView(): Promise<VueWrapper> {
    router = createRouter({
        history: createMemoryHistory(),
        routes: [{ path: "/resources/scratchpad", component: ScratchpadView }],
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

function bodyOf(call: number): Record<string, unknown> {
    return JSON.parse(String(requestMock.mock.calls[call]?.[1]?.body ?? "{}"));
}

beforeEach(() => {
    requestMock.mockReset();
    requestMock.mockImplementation(async (path, options) => {
        if (path === "/scratchpad/notebooks?includeArchived=false") {
            return list();
        }
        if (path === "/scratchpad/notebooks/notebook-a" && !options?.method) {
            return NOTEBOOK;
        }
        if (path === "/scratchpad/notebooks/notebook-a" && options?.method === "PATCH") {
            const payload = JSON.parse(String(options.body));
            return {
                ...BASE,
                title: payload.title,
                revision: BASE.revision + 1,
                ttlDays: payload.ttlDays,
                stats: {
                    lines: String(payload.body).split("\n").length - 1,
                    nonEmptyLines: 2,
                    paragraphs: 1,
                    codePoints: 12,
                    utf8Bytes: 12,
                },
            };
        }
        if (path === "/scratchpad/notebooks" && options?.method === "POST") {
            return {
                ...BASE,
                id: "notebook-new",
                title: "Untitled notebook",
                revision: 0,
                stats: { lines: 0, nonEmptyLines: 0, paragraphs: 0, codePoints: 0, utf8Bytes: 0 },
            };
        }
        if (path.includes("/archive")) {
            return { ...BASE, archivedAt: "2026-12-09T00:00:00Z", readable: false };
        }
        throw new Error(`unexpected request ${options?.method ?? "GET"} ${path}`);
    });
});

afterEach(() => {
    for (const wrapper of wrappers) wrapper.unmount();
    wrappers = [];
    vi.restoreAllMocks();
    document.body.innerHTML = "";
});

describe("ScratchpadView multi-notebook", () => {
    it("lists notebooks and loads the selected full text", async () => {
        const wrapper = await mountView();

        expect(requestMock).toHaveBeenCalledWith("/scratchpad/notebooks?includeArchived=false");
        expect(requestMock).toHaveBeenCalledWith("/scratchpad/notebooks/notebook-a");
        expect(wrapper.find('[data-testid="scratchpad-item-notebook-a"]').text()).toContain("Alpha");
        expect(
            (wrapper.find('[data-testid="scratchpad-body-input"]').element as HTMLTextAreaElement)
                .value,
        ).toContain("Alpha line");
        expect(wrapper.find('[data-testid="scratchpad-replace"]').exists()).toBe(false);
    });

    it("saves the full body and title without a range replacement", async () => {
        const wrapper = await mountView();
        await wrapper.find('[data-testid="scratchpad-title"]').setValue("Renamed");
        await wrapper.find('[data-testid="scratchpad-body-input"]').setValue("Full replacement\n");
        await wrapper.find('[data-testid="scratchpad-save"]').trigger("click");
        await flushPromises();

        const patch = requestMock.mock.calls.find(
            ([path, options]) =>
                path === "/scratchpad/notebooks/notebook-a" && options?.method === "PATCH",
        );
        expect(patch).toBeTruthy();
        expect(JSON.parse(String(patch?.[1]?.body))).toMatchObject({
            revision: 3,
            title: "Renamed",
            body: "Full replacement\n",
        });
        expect(
            requestMock.mock.calls.some(([path]) => String(path).includes("replace-range")),
        ).toBe(false);
    });

    it("creates a new independent notebook", async () => {
        const wrapper = await mountView();
        await wrapper.find('[data-testid="scratchpad-new"]').trigger("click");
        await flushPromises();

        const create = requestMock.mock.calls.find(
            ([path, options]) => path === "/scratchpad/notebooks" && options?.method === "POST",
        );
        expect(JSON.parse(String(create?.[1]?.body))).toMatchObject({
            title: "未命名记事簿",
            body: "",
        });
    });

    it("archives after explicit confirmation and never calls a range or clear route", async () => {
        const wrapper = await mountView();
        await wrapper.find('[data-testid="scratchpad-archive"]').trigger("click");
        await wrapper.find('[data-testid="scratchpad-archive"]').trigger("click");
        await flushPromises();

        const archive = requestMock.mock.calls.find(([path]) => String(path).includes("/archive"));
        expect(archive).toBeTruthy();
        expect(requestMock.mock.calls.some(([path]) => String(path).includes("replace-range")))
            .toBe(false);
        expect(requestMock.mock.calls.some(([path]) => String(path).includes("/clear")))
            .toBe(false);
    });

    it("shows archived notebooks with a restore action", async () => {
        requestMock.mockImplementation(async (path) => {
            if (path === "/scratchpad/notebooks?includeArchived=true") {
                return list([ARCHIVED]);
            }
            throw new Error(`unexpected ${path}`);
        });
        const wrapper = await mountView();
        await wrapper.find('[data-testid="scratchpad-tab-archived"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="scratchpad-item-notebook-b"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="scratchpad-restore-notebook-b"]').exists()).toBe(true);
    });
});
