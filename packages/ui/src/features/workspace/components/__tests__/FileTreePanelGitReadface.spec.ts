import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import FileTreePanel from "../FileTreePanel.vue";
import { i18n } from "../../../../i18n";

/**
 * 「文件」页签只留文件树。
 *
 * 反面判据：把「不必切换面板」误读成「把 git 状态塞进文件面板」，会让文件页签重新长出
 * 仓库状态块。判据：DOM 侧 `workspace-git-readface*` 全部不存在。
 */

const { wsStub, authStub, apiStub, toastStub } = vi.hoisted(() => ({
    wsStub: {
        workspaceId: "workspace-a",
        fileTree: [{ name: "README.md", path: "README.md", type: "file", size: 12 }],
        isMultiRoot: false,
        workspaceRoots: [] as { id: string; alias: string | null; position: number }[],
        rootTrees: new Map<string, { loaded: boolean; nodes: unknown[] }>(),
        rootTreeState: () => ({ loading: false, loaded: true, nodes: [], error: null }),
        isRootExpanded: () => false,
        primaryRootId: null as string | null,
        primaryRootPath: null as string | null,
        activeFilePath: null as string | null,
        activeDirPath: null as string | null,
        treeError: null as string | null,
        treeErrorKind: "other" as string,
        errorScope: null as string | null,
        fileOpError: null as unknown,
        loading: false,
        loadTree: vi.fn<() => Promise<void>>(async () => {}),
        refreshTree: vi.fn<() => Promise<void>>(async () => {}),
        createFile: vi.fn<(path: string, name: string) => Promise<null>>(async () => null),
        openImportDialog: vi.fn<() => void>(),
        loadRootTree: vi.fn<() => Promise<void>>(async () => {}),
        toggleRoot: vi.fn<(rootId: string) => void>(),
        clearFileOpError: vi.fn<() => void>(),
    },
    authStub: {
        canWriteWorkspace: true,
        currentWorkspaceId: "workspace-a",
        workspace: { name: "ws-a" },
        refreshWorkspace: vi.fn<() => Promise<void>>(async () => {}),
    },
    apiStub: {
        listWorkspaceNestedRepos: vi.fn<() => Promise<unknown[]>>(async () => []),
        addWorkspaceRoot: vi.fn<() => Promise<unknown>>(async () => ({})),
    },
    toastStub: {
        success: vi.fn<(message?: string) => void>(),
        error: vi.fn<(message?: string) => void>(),
    },
}));

vi.mock("../stores/workspace", async (importOriginal) => ({
    ...(await importOriginal<Record<string, unknown>>()),
    useWorkspaceStore: () => wsStub,
}));
vi.mock("../../../../stores/auth", () => ({ useAuthStore: () => authStub }));
vi.mock("vue-sonner", () => ({ toast: toastStub }));
vi.mock("../../../../composables/api", (importOriginal) => ({
    ...(importOriginal as unknown as Record<string, unknown>),
    api: apiStub,
    ApiError: class extends Error {},
}));

beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
    sessionStorage.clear();
});

describe("文件面板不再镜像仓库状态", () => {
    it("树面板里没有仓库状态块", async () => {
        const wrapper = mount(FileTreePanel, {
            global: { plugins: [i18n], stubs: { FileTree: true } },
        });
        await flushPromises();

        for (const testid of [
            "workspace-git-readface",
            "workspace-git-readface-head-hint",
            "workspace-git-readface-count",
            "workspace-git-readface-entries",
            "workspace-git-readface-no-repo",
            "workspace-git-readface-loading",
        ]) {
            expect(wrapper.find(`[data-testid="${testid}"]`).exists(), testid).toBe(false);
        }
    });

    it("非 Git 工作区不再在文件页签里报「不是 Git 仓库」", async () => {
        const wrapper = mount(FileTreePanel, {
            global: { plugins: [i18n], stubs: { FileTree: true } },
        });
        await flushPromises();

        expect(wrapper.text()).not.toContain("不是 Git 仓库");
        expect(wrapper.find('[data-testid="workspace-git-readface"]').exists()).toBe(false);
    });

    it("面板仍是文件树：树本体照常渲染，git 文案零出现", async () => {
        const wrapper = mount(FileTreePanel, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-tree-head"]').exists()).toBe(true);
        const text = wrapper.text();
        // 改前这两串是面板顶部块的全部文案（zh 默认 locale：仓库状态 / HEAD）。
        expect(text).not.toContain("仓库状态");
        expect(text).not.toContain("HEAD");
    });

    /**
     * （触控目标，WCAG 2.2 SC 2.5.8 ≥24×24）：树头四个按钮 `p-1` + `size-3.5`
     * ⇒ **19.25×19.25**（3.5px 栅格：3.5 + 12.25 + 3.5；4px 栅格同一组类是 4 + 14 + 4 = 22，
     * 两值都 <24）；四者互相**矩形距 0**、圆心距 **22.75 < 24**（4px 栅格是 22），且都欠尺寸
     * ⇒ Spacing 例外不成立 ⇒ 真缺陷。补 `min-h-7 min-w-7` = 7 × **4px** = **28px** 达标
     * （本仓 `--spacing` = 4 ⇒ `min-h-7` = 7 × 4 = **28px**；
     * 图标仍 `size-3.5`（今天 14px）不放大。
     * jsdom 不求值 Tailwind ⇒ 这里钉类名，真 rect 归 Playwright 复测。
     */
    it("树头四键命中盒 ≥24×24（min-h-7 min-w-7），图标档位不变", () => {
        const wrapper = mount(FileTreePanel, {
            global: { plugins: [i18n], stubs: { FileTree: true } },
        });

        for (const testid of [
            "workspace-file-create",
            "workspace-file-upload",
            "workspace-file-refresh",
            "workspace-toolbar-toggle-tree",
        ]) {
            const button = wrapper.get(`[data-testid="${testid}"]`);
            expect(button.classes(), testid).toEqual(
                expect.arrayContaining(["min-h-7", "min-w-7", "items-center", "justify-center"]),
            );
            expect(button.get("svg").classes(), testid).toContain("size-3.5");
        }
    });
});
