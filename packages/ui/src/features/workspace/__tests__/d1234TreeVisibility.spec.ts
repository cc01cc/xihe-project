import { describe, it, expect, beforeEach, vi } from "vitest";
import { setActivePinia, createPinia } from "pinia";
import { mount } from "@vue/test-utils";
import { useWorkspaceStore, isEmptyDirectoryNode } from "../stores/workspace";
import { api } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import type * as fileServiceModule from "../composables/fileService";
import FileTree from "../components/FileTree.vue";
import { i18n } from "../../../i18n";
import type { FileNode } from "../../../types";

/**
 * D-1234（台账 lead-decisions-ledger.md:9449-9452，用户 2026-11-14 00:1x 裁）：
 * 文件树「都显示」—— dotfile 排在普通文件之后、置灰；空目录可见且淡样式。
 * 边界与 T2/T4 独立成立：**显示 dotfile ≠ 显示 .git**（.git 目录属 VCS 内部，不进树）。
 *
 * 本 spec 四条各自独立可红（task-484 变异验证口径）：
 *   A 排序：dotfile 排普通文件后
 *   B VCS：.git 目录不进树；.git 作为文件（worktree gitdir 指针）保留
 *   C 空目录：可见 + store 层露出 isEmpty 判据 + 渲染淡样式
 *   D 例外：空 logs 仍隐藏（D-1234 由 Lead 裁为合法例外），非空 logs 仍可见
 */

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            listDirectory: vi.fn<typeof apiModule.api.listDirectory>(),
        },
    };
});

vi.mock("../composables/fileService", () => ({
    readFilePreview: vi.fn<typeof fileServiceModule.readFilePreview>(),
}));

vi.mock("../../../stores/session", () => ({
    useSessionStore: () => ({
        currentSessionId: null,
        currentSessionAttachments: [],
        currentSessionFileContext: undefined,
        currentAgentIds: [],
        setFileContext: vi.fn<(file: unknown) => void>(),
    }),
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        workspace: {
            id: "ws-test",
            hostPath: "H:/mock/ws",
            defaultWorkingRootId: "ws-test",
            roots: [
                {
                    id: "ws-test",
                    alias: "ws",
                    position: 0,
                    access: "write",
                    default: true,
                    path: null,
                },
            ],
        },
        currentWorkspaceId: "ws-test",
        canWriteWorkspace: true,
    }),
}));

const mockedApi = vi.mocked(api, true);

type Entry = { name: string; type: "file" | "directory"; size?: number };

// 只在根层返回给定条目；子目录返回空列表 —— 否则 fetchDirectoryTree 会沿目录项无限递归
// （第一版就踩了这个：mock 忽略 path ⇒ worker 直接崩，错误看起来像产品问题）。
function mockListing(entries: Entry[]) {
    mockedApi.listDirectory.mockImplementation((path: string) =>
        Promise.resolve({ entries: path === "" ? entries : [] } as never),
    );
}

async function loadTree() {
    const store = useWorkspaceStore();
    await store.loadTree();
    return store;
}

function names(nodes: FileNode[]): string[] {
    return nodes.map((n) => n.name);
}

describe("D-1234 文件树可见性（task-484）", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.clearAllMocks();
        localStorage.clear();
    });

    // ---- A 排序：dotfile 排普通文件之后 ----
    it("A: dotfile 排在普通文件之后（组内），目录仍整体在前", async () => {
        mockListing([
            { name: ".editorconfig", type: "file" },
            { name: "a.ts", type: "file" },
            { name: "README.md", type: "file" },
            { name: ".env", type: "file" },
            { name: ".github", type: "directory" },
            { name: "src", type: "directory" },
        ]);
        const store = await loadTree();
        expect(names(store.fileTree)).toEqual([
            "src",
            ".github",
            "a.ts",
            "README.md",
            ".editorconfig",
            ".env",
        ]);
    });

    // ---- B VCS 内部：.git 目录不进树，.git 文件保留 ----
    it("B: .git 目录不进树", async () => {
        mockListing([
            { name: ".git", type: "directory" },
            { name: "src", type: "directory" },
            { name: "a.ts", type: "file" },
        ]);
        const store = await loadTree();
        expect(names(store.fileTree)).not.toContain(".git");
        expect(names(store.fileTree)).toEqual(["src", "a.ts"]);
    });

    it("B: .git 作为文件（worktree gitdir 指针）保留 —— T3 要求可读", async () => {
        mockListing([
            { name: ".git", type: "file", size: 42 },
            { name: "a.ts", type: "file" },
        ]);
        const store = await loadTree();
        const git = store.fileTree.find((n) => n.name === ".git");
        expect(git).toBeDefined();
        expect(git?.type).toBe("file");
    });

    // ---- C 空目录：可见 + store 判据 + 渲染淡样式 ----
    it("C: 空目录可见，且 store 露出 isEmpty 判据", async () => {
        mockListing([
            { name: "empty-dir", type: "directory" },
            { name: "src", type: "directory" },
            { name: "a.ts", type: "file" },
        ]);
        const store = await loadTree();
        const emptyDir = store.fileTree.find((n) => n.name === "empty-dir");
        expect(emptyDir).toBeDefined();
        expect(isEmptyDirectoryNode(emptyDir as FileNode)).toBe(true);
        const src = store.fileTree.find((n) => n.name === "src");
        expect(isEmptyDirectoryNode(src as FileNode)).toBe(true); // src 无子项 ⇒ 也是空
        const file = store.fileTree.find((n) => n.name === "a.ts");
        expect(isEmptyDirectoryNode(file as FileNode)).toBe(false);
    });

    // task-519 / 484 复盘：**挂产品组件**（FileTree = reka Tree + TreeNodeList，产品路径就是这条）。
    // 旧版 mount 的是 FileTreeNode.vue —— 那个组件在产品路径上根本没有 import（被 abccd7004 起
    // 的 TreeNodeList 取代），于是这两条断言一直在测一个不存在的页面（D-1409 同族：
    // 判据的作用对象不在产品路径上 ⇒ 绿了也证明不了什么）。
    // 真实 i18n 实例：产品路径上的 FileNodeMenu 用 useI18n —— 不给插件时挂载直接抛
    // 「Need to install with app.use function」，那会让断言红成"挂载失败"而不是"判据不成立"。
    const mountTree = (nodes: FileNode[]) =>
        mount(FileTree, { props: { nodes }, global: { plugins: [i18n] } });

    it("C: 空目录节点渲染带淡样式标记，非空不带（挂产品组件 FileTree）", () => {
        const emptyDir: FileNode = {
            name: "empty-dir",
            path: "empty-dir",
            type: "directory",
            children: [],
        };
        const nonEmpty: FileNode = {
            name: "src",
            path: "src",
            type: "directory",
            children: [{ name: "a.ts", path: "src/a.ts", type: "file" }],
        };
        const wrapper = mountTree([emptyDir, nonEmpty]);
        const emptyRows = wrapper.findAll('[data-empty-dir="true"]');
        expect(emptyRows, "空目录行必须带 data-empty-dir").toHaveLength(1);
        expect(emptyRows[0].text()).toContain("empty-dir");
        expect(emptyRows[0].classes(), "空目录要淡（opacity-60）").toContain("opacity-60");
        // 非空目录不得带标记（否则"淡样式"就没有判别力）
        expect(wrapper.findAll("[data-empty-dir]")).toHaveLength(1);
    });

    // ---- D 例外：空 logs 仍隐藏 ----
    it("D: 空 logs 目录仍隐藏（Lead 裁定的合法例外）", async () => {
        mockListing([
            { name: "logs", type: "directory" },
            { name: "empty-dir", type: "directory" },
            { name: "a.ts", type: "file" },
        ]);
        const store = await loadTree();
        expect(names(store.fileTree)).not.toContain("logs");
        expect(names(store.fileTree)).toContain("empty-dir");
    });

    it("D: 非空 logs 目录仍可见（不是一刀切隐藏 logs）", async () => {
        mockedApi.listDirectory.mockImplementation((path: string) =>
            Promise.resolve({
                entries: (path === "logs"
                    ? [{ name: "app.log", type: "file" }]
                    : [{ name: "logs", type: "directory" }]) as Entry[],
            } as never),
        );
        const store = await loadTree();
        const logs = store.fileTree.find((n) => n.name === "logs");
        expect(logs).toBeDefined();
        expect(logs?.children?.map((c) => c.name)).toEqual(["app.log"]);
    });

    // ---- 渲染：dotfile 置灰，非 dotfile 不受影响 ----
    it("dotfile 行带置灰标记与 muted class，普通文件不带（挂产品组件 FileTree）", () => {
        const dot: FileNode = { name: ".editorconfig", path: ".editorconfig", type: "file" };
        const plain: FileNode = { name: "a.ts", path: "a.ts", type: "file" };
        const wrapper = mountTree([dot, plain]);
        const dotRows = wrapper.findAll('[data-dotfile="true"]');
        expect(dotRows, "dotfile 行必须带 data-dotfile").toHaveLength(1);
        expect(dotRows[0].text()).toContain(".editorconfig");
        expect(dotRows[0].get(".truncate").classes()).toContain("text-muted-foreground");

        const plainRow = wrapper.findAll("button").find((b) => b.text().includes("a.ts"));
        expect(plainRow, "普通文件行必须存在").toBeDefined();
        expect(plainRow?.attributes("data-dotfile")).toBeUndefined();
        expect(plainRow?.get(".truncate").classes()).not.toContain("text-muted-foreground");
    });
});
