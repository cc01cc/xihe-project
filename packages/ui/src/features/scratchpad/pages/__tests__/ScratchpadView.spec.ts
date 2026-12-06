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

const NOTEBOOK = {
    id: "notebook-a",
    ownerPrincipalType: "user" as const,
    ownerPrincipalId: "owner-a",
    homeScope: "instance" as const,
    revision: 3,
    ttlDays: 7,
    expiresAt: "2027-01-01T00:00:00Z",
    deletedAt: null,
    createdAt: "2026-12-01T00:00:00Z",
    updatedAt: "2026-12-02T00:00:00Z",
    stats: {
        lines: 4,
        nonEmptyLines: 3,
        paragraphs: 2,
        codePoints: 42,
        utf8Bytes: 64,
    },
    readable: true,
};

const EMPTY_NOTEBOOK = {
    ...NOTEBOOK,
    id: null,
    revision: 0,
    expiresAt: null,
    createdAt: null,
    updatedAt: null,
    stats: { lines: 0, nonEmptyLines: 0, paragraphs: 0, codePoints: 0, utf8Bytes: 0 },
};

function readWindow(overrides: Record<string, unknown> = {}) {
    return {
        ...NOTEBOOK,
        text: "1\tAlpha",
        fromLine: 1,
        toLine: 1,
        truncated: false,
        sampled: false,
        mode: "lines",
        cursor: { revision: 3, nextLine: 2 },
        source: "notebook.read",
        ...overrides,
    };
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

function writeBody(call: number): Record<string, unknown> {
    return JSON.parse(String(requestMock.mock.calls[call]?.[1]?.body ?? "{}"));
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

describe("ScratchpadView single notebook", () => {
    it("loads only the authenticated owner's notebook and renders server statistics", async () => {
        requestMock.mockResolvedValueOnce(NOTEBOOK);
        const wrapper = await mountView();

        expect(requestMock).toHaveBeenCalledWith("/scratchpad/notebook");
        expect(wrapper.text()).toContain("64");
        expect(wrapper.text()).toContain("2");
        expect(wrapper.text()).not.toContain("便签列表");
        expect(wrapper.find('[data-testid="scratchpad-new"]').exists()).toBe(false);
    });

    it("shows a readable empty state with no notes collection controls", async () => {
        requestMock.mockResolvedValueOnce(EMPTY_NOTEBOOK);
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="scratchpad-empty"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("记事本还是空的");
        expect(wrapper.find('[role="tablist"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="scratchpad-read-panel"]').exists()).toBe(false);
    });

    it("appends with the current revision, an operation key and the selected TTL", async () => {
        requestMock.mockResolvedValueOnce(NOTEBOOK);
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-append-input"]').setValue("Next line");
        requestMock.mockResolvedValueOnce({ ...NOTEBOOK, revision: 4 });
        requestMock.mockResolvedValueOnce(readWindow({ revision: 4 }));
        await wrapper.get('[data-testid="scratchpad-append"]').trigger("click");
        await flushPromises();

        expect(requestMock).toHaveBeenNthCalledWith(
            2,
            "/scratchpad/notebook/append",
            expect.objectContaining({ method: "POST" }),
        );
        expect(writeBody(1)).toMatchObject({
            body: "Next line",
            revision: 3,
            ttlDays: 7,
        });
        expect(writeBody(1).operationKey).toEqual(expect.any(String));
        expect(wrapper.text()).toContain("已保存");
    });

    it("replaces a server line range explicitly and sends the inclusive bounds", async () => {
        requestMock.mockResolvedValueOnce(NOTEBOOK);
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-replace-start"]').setValue("2");
        await wrapper.get('[data-testid="scratchpad-replace-end"]').setValue("3");
        await wrapper.get('[data-testid="scratchpad-replace-input"]').setValue("Replacement");
        requestMock.mockResolvedValueOnce({ ...NOTEBOOK, revision: 4 });
        requestMock.mockResolvedValueOnce(readWindow({ revision: 4 }));
        await wrapper.get('[data-testid="scratchpad-replace"]').trigger("click");
        await flushPromises();

        expect(requestMock).toHaveBeenNthCalledWith(
            2,
            "/scratchpad/notebook/replace-range",
            expect.objectContaining({ method: "POST" }),
        );
        expect(writeBody(1)).toMatchObject({
            body: "Replacement",
            startLine: 2,
            endLine: 3,
            revision: 3,
        });
    });

    it("requires a second clear click before sending the destructive write", async () => {
        requestMock.mockResolvedValueOnce(NOTEBOOK);
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-clear"]').trigger("click");
        expect(wrapper.get('[data-testid="scratchpad-clear"]').text()).toContain(
            "再次选择清空以确认",
        );
        expect(requestMock).toHaveBeenCalledTimes(1);

        requestMock.mockResolvedValueOnce({ ...EMPTY_NOTEBOOK, revision: 4 });
        requestMock.mockResolvedValueOnce(readWindow({ text: "", revision: 4 }));
        await wrapper.get('[data-testid="scratchpad-clear"]').trigger("click");
        await flushPromises();

        expect(requestMock).toHaveBeenNthCalledWith(
            2,
            "/scratchpad/notebook/clear",
            expect.objectContaining({ method: "POST" }),
        );
        expect(writeBody(1)).toMatchObject({ revision: 3, ttlDays: 7 });
        expect(writeBody(1)).not.toHaveProperty("body");
        expect(wrapper.get('[data-testid="scratchpad-clear"]').text()).not.toContain(
            "再次选择清空以确认",
        );
    });

    it("surfaces a stable conflict message, refreshes metadata, and keeps the draft", async () => {
        requestMock.mockResolvedValueOnce(NOTEBOOK);
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-append-input"]').setValue("Unsaved draft");
        requestMock.mockRejectedValueOnce({
            problem: { code: "SCRATCHPAD_CONFLICT", detail: "stale server detail" },
        });
        requestMock.mockResolvedValueOnce({ ...NOTEBOOK, revision: 5 });
        await wrapper.get('[data-testid="scratchpad-append"]').trigger("click");
        await flushPromises();

        expect(wrapper.get('[data-testid="scratchpad-write-error"]').text()).toContain(
            i18n.global.t("workspaceNav.scratchpadPage.conflict"),
        );
        expect(wrapper.get('[data-testid="scratchpad-append-input"]').element).toHaveProperty(
            "value",
            "Unsaved draft",
        );
        expect(requestMock).toHaveBeenLastCalledWith("/scratchpad/notebook");
        expect(wrapper.text()).toContain("revision 5");
        expect(wrapper.text()).not.toContain("stale server detail");
    });

    it("exports a Markdown file from the server's notebook body only", async () => {
        requestMock.mockResolvedValueOnce(NOTEBOOK);
        const wrapper = await mountView();
        const createObjectUrl = vi.fn<(blob: Blob) => string>(() => "blob:notebook");
        const revokeObjectUrl = vi.fn<(url: string) => void>();
        const downloadClick = vi
            .spyOn(HTMLAnchorElement.prototype, "click")
            .mockImplementation(() => undefined);
        vi.stubGlobal("URL", {
            createObjectURL: createObjectUrl,
            revokeObjectURL: revokeObjectUrl,
        });
        requestMock.mockResolvedValueOnce({
            ...NOTEBOOK,
            bodyMarkdown: "# Private\n\nOnly my text",
            source: "notebook.export",
        });

        await wrapper.get('[data-testid="scratchpad-export"]').trigger("click");
        await flushPromises();

        expect(requestMock).toHaveBeenLastCalledWith(
            "/scratchpad/notebook/export",
            expect.objectContaining({ headers: undefined }),
        );
        expect(createObjectUrl).toHaveBeenCalledOnce();
        expect(await createObjectUrl.mock.calls[0]?.[0].text()).toBe("# Private\n\nOnly my text");
        expect(downloadClick).toHaveBeenCalledOnce();
        expect(revokeObjectUrl).toHaveBeenCalledWith("blob:notebook");
        expect(wrapper.text()).toContain("记事本已导出为 Markdown");
    });

    it("shows a localized load failure and never renders a bare i18n key", async () => {
        requestMock.mockRejectedValueOnce({ problem: { code: "FORBIDDEN" } });
        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="scratchpad-load-error"]').text()).toContain(
            "没有权限执行该操作",
        );
        expect(wrapper.text()).not.toContain("workspaceNav.scratchpadPage.");
    });

    it("labels sampled reads and exposes the next-window cursor action", async () => {
        requestMock.mockResolvedValueOnce(NOTEBOOK);
        const wrapper = await mountView();

        requestMock.mockResolvedValueOnce(
            readWindow({ mode: "sampled", sampled: true, fromLine: 2, toLine: 4, truncated: true }),
        );
        await wrapper.get('[data-testid="scratchpad-read-mode-sampled"]').trigger("click");
        await wrapper.get('[data-testid="scratchpad-read"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="scratchpad-sampled"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("抽样结果");
        expect(wrapper.find('[data-testid="scratchpad-read-next"]').exists()).toBe(true);
        expect(requestMock).toHaveBeenLastCalledWith(
            "/scratchpad/notebook/read?mode=sampled&fromLine=1&everyN=2",
        );
    });

    it("preserves the draft when the user cancels the leave prompt", async () => {
        requestMock.mockResolvedValueOnce(NOTEBOOK);
        const wrapper = await mountView();

        await wrapper.get('[data-testid="scratchpad-append-input"]').setValue("Keep me");
        await wrapper.get('[data-testid="go-mcp"]').trigger("click");
        await flushPromises();

        expect(router.currentRoute.value.fullPath).toBe("/resources/scratchpad");
        expect(wrapper.get('[data-testid="scratchpad-leave-confirm"]').text()).toContain(
            "记事本有未保存的输入。",
        );
        await wrapper.get('[data-testid="scratchpad-leave-keep"]').trigger("click");
        await flushPromises();

        expect(router.currentRoute.value.fullPath).toBe("/resources/scratchpad");
        expect(wrapper.get('[data-testid="scratchpad-append-input"]').element).toHaveProperty(
            "value",
            "Keep me",
        );
    });
});
