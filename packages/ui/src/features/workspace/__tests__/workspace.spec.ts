import { describe, it, expect, beforeEach, vi } from "vitest";
import { setActivePinia, createPinia } from "pinia";
import { useWorkspaceStore, classifyTreeErrorCode } from "../stores/workspace";
import { ApiError, api } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import type * as fileServiceModule from "../composables/fileService";

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            deleteFile: vi.fn<typeof apiModule.api.deleteFile>(),
            writeFile: vi.fn<typeof apiModule.api.writeFile>(),
            readFile: vi.fn<typeof apiModule.api.readFile>(),
            readFileRange: vi.fn<typeof apiModule.api.readFileRange>(),
            listDirectory: vi.fn<typeof apiModule.api.listDirectory>(),
            moveFile: vi.fn<typeof apiModule.api.moveFile>(),
            copyFile: vi.fn<typeof apiModule.api.copyFile>(),
            createDirectory: vi.fn<typeof apiModule.api.createDirectory>(),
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
            defaultWorkingRootId: "ws-test",
            roots: [
                {
                    id: "ws-test",
                    alias: "alpha",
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

function problemError(status: number, code: string): ApiError {
    return new ApiError({ status, code, detail: code, requestId: "test" });
}

describe("workspace store highlightFile", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
    });

    it("expands parent directories for a nested path", () => {
        const store = useWorkspaceStore();
        store.highlightFile("src/components/Button.tsx");
        expect(store.expandedPaths.has("src")).toBe(true);
        expect(store.expandedPaths.has("src/components")).toBe(true);
        // task-76 改断言：**原断言锁的是错误语义**（`expandedPaths` 名义是「展开的目录集合」，
        // 而文件永远没有子项 —— `TreeNodeList.vue` 要 `node.children` 存在才渲染子级 ——
        // 所以把文件路径塞进去是语义污染，不是能力）。改成「祖先都在、文件自身不在」。
        // 这不是迁就新代码：它一直是错的，只是此前没人问过「文件为什么会在展开集合里」。
        expect(store.expandedPaths.has("src/components/Button.tsx")).toBe(false);
    });

    it("sets activeFilePath if file is already open", () => {
        const store = useWorkspaceStore();
        store.openFiles.set("test.txt", {
            path: "test.txt",
            name: "test.txt",
            content: "",
            originalContent: "",
            language: "plaintext",
            modified: false,
            loading: false,
        });
        store.highlightFile("test.txt");
        expect(store.activeFilePath).toBe("test.txt");
    });

    it("handles single-segment paths", () => {
        const store = useWorkspaceStore();
        store.highlightFile("README.md");
        // task-76 改断言：根级文件**没有祖先目录** ⇒ 展开集合应为空（原断言锁的是同一个
        // 错误语义：单段文件路径被当成「要展开的目录」）。
        expect(store.expandedPaths.size).toBe(0);
        expect(store.expandedPaths.has("README.md")).toBe(false);
    });
});

describe("workspace store deleteNode (B-2 failure semantics)", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.clearAllMocks();
    });

    it("returns true and clears the open file on success", async () => {
        mockedApi.deleteFile.mockResolvedValue(undefined);
        mockedApi.listDirectory.mockResolvedValue({ entries: [] });
        const store = useWorkspaceStore();
        store.openFiles.set("gone.txt", {
            path: "gone.txt",
            name: "gone.txt",
            content: "",
            originalContent: "",
            language: "plaintext",
            modified: false,
            loading: false,
        });
        const result = await store.deleteNode("gone.txt");
        expect(result).toBe(true);
        expect(store.openFiles.has("gone.txt")).toBe(false);
    });

    it("returns false and records treeError on 404 (no throw, no fake success)", async () => {
        mockedApi.deleteFile.mockRejectedValue(problemError(404, "FILE_NOT_FOUND"));
        const store = useWorkspaceStore(),
            result = await store.deleteNode("missing.txt");
        expect(result).toBe(false);
        // 0706 错误 i18n 统一：FILE_NOT_FOUND 走通用文案，错误码保留在文案里（不再回显英文 detail）。
        expect(store.treeError).toBe("操作失败，请稍后重试（FILE_NOT_FOUND）");
    });

    it("returns false and records treeError on 500", async () => {
        mockedApi.deleteFile.mockRejectedValue(problemError(500, "RUNTIME_ERROR"));
        const store = useWorkspaceStore(),
            result = await store.deleteNode("x.txt");
        expect(result).toBe(false);
        expect(store.treeError).toContain("工作区执行服务未就绪");
    });
});

describe("workspace store createFile (Q-3 same-mode fix)", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.clearAllMocks();
    });

    it("returns true on success", async () => {
        mockedApi.writeFile.mockResolvedValue({ success: true });
        mockedApi.listDirectory.mockResolvedValue({ entries: [] });
        const store = useWorkspaceStore(),
            result = await store.createFile("src", "new.ts");
        expect(result).toBe(true);
        expect(mockedApi.writeFile).toHaveBeenCalledWith("src/new.ts", "", "ws-test", "ws-test");
    });

    it("returns false and records treeError on failure", async () => {
        mockedApi.writeFile.mockRejectedValue(problemError(400, "INVALID_REQUEST"));
        const store = useWorkspaceStore(),
            result = await store.createFile("", "bad");
        expect(result).toBe(false);
        // 0706 错误 i18n 统一：INVALID_REQUEST 走通用文案，错误码保留在文案里。
        expect(store.treeError).toBe("操作失败，请稍后重试（INVALID_REQUEST）");
    });
});

describe("workspace store rename/move/duplicate/mkdir (M3)", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.clearAllMocks();
    });

    it("renameNode validates name and remaps open file", async () => {
        mockedApi.listDirectory.mockResolvedValue({ entries: [] });
        const store = useWorkspaceStore();
        expect(await store.renameNode("a.txt", "")).toBe(false);
        expect(await store.renameNode("a.txt", "b/c")).toBe(false);
        expect(store.treeError).toContain("Invalid name");

        store.openFiles.set("a.txt", {
            path: "a.txt",
            name: "a.txt",
            content: "x",
            originalContent: "x",
            language: "plaintext",
            modified: false,
            loading: false,
        });
        store.activeFilePath = "a.txt";
        mockedApi.moveFile.mockResolvedValue({ success: true });
        const result = await store.renameNode("a.txt", "b.txt");
        expect(result).toBe(true);
        expect(mockedApi.moveFile).toHaveBeenCalledWith("a.txt", "b.txt", "ws-test", "ws-test");
        expect(store.activeFilePath).toBe("b.txt");
        expect(store.openFiles.has("b.txt")).toBe(true);
    });

    it("renameNode records treeError on backend failure", async () => {
        mockedApi.moveFile.mockRejectedValue(problemError(404, "FILE_NOT_FOUND"));
        const store = useWorkspaceStore();
        expect(await store.renameNode("a.txt", "b.txt")).toBe(false);
        expect(store.treeError).toContain("Failed to rename");
    });

    it("moveNode closes the file and keeps expansion", async () => {
        mockedApi.moveFile.mockResolvedValue({ success: true });
        mockedApi.listDirectory.mockResolvedValue({ entries: [] });
        const store = useWorkspaceStore();
        store.openFiles.set("src/a.txt", {
            path: "src/a.txt",
            name: "a.txt",
            content: "",
            originalContent: "",
            language: "plaintext",
            modified: false,
            loading: false,
        });
        const result = await store.moveNode("src/a.txt", "dst");
        expect(result).toBe(true);
        expect(mockedApi.moveFile).toHaveBeenCalledWith(
            "src/a.txt",
            "dst/a.txt",
            "ws-test",
            "ws-test",
        );
        expect(store.openFiles.has("src/a.txt")).toBe(false);
    });

    it("duplicateNode appends -copy before extension", async () => {
        mockedApi.copyFile.mockResolvedValue({ success: true });
        mockedApi.listDirectory.mockResolvedValue({ entries: [] });
        const store = useWorkspaceStore();
        expect(await store.duplicateNode("src/a.txt")).toBe(true);
        expect(mockedApi.copyFile).toHaveBeenCalledWith("src/a.txt", "src/a-copy.txt", {
            workspaceId: "ws-test",
            rootId: "ws-test",
        });
    });

    it("createDirectory validates name and calls mkdir", async () => {
        mockedApi.createDirectory.mockResolvedValue({ success: true });
        mockedApi.listDirectory.mockResolvedValue({ entries: [] });
        const store = useWorkspaceStore();
        expect(await store.createDirectory("src", "")).toBe(false);
        expect(await store.createDirectory("src", "a/b")).toBe(false);
        expect(await store.createDirectory("src", "assets")).toBe(true);
        expect(mockedApi.createDirectory).toHaveBeenCalledWith("src/assets", "ws-test", "ws-test");
    });
});

describe("workspace store openFile preview routing (PLAN-292 T6)", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.clearAllMocks();
    });

    it("routes raster images through the binary-safe read and stores a data URL", async () => {
        const store = useWorkspaceStore();
        vi.mocked(api.readFileRange).mockResolvedValue({
            content: "aGk=",
            total_lines: 0,
            is_binary: true,
        });

        await store.openFile("pics/photo.png");

        expect(api.readFileRange).toHaveBeenCalledWith(
            "pics/photo.png",
            "ws-test",
            undefined,
            undefined,
            "ws-test",
        );
        expect(store.openFiles.get("pics/photo.png")?.content).toBe("data:image/png;base64,aGk=");
    });

    it("rejects a non-binary result for raster extensions instead of rendering garbage", async () => {
        const store = useWorkspaceStore();
        vi.mocked(api.readFileRange).mockResolvedValue({
            content: "text?",
            total_lines: 3,
            is_binary: false,
        });

        await store.openFile("pics/photo.png");

        expect(store.openFiles.has("pics/photo.png")).toBe(false);
        expect(store.treeError).toContain("not a binary file");
    });

    it("wraps svg text content as a utf8 data URL without the binary path", async () => {
        const store = useWorkspaceStore(),
            { readFilePreview } = await import("../composables/fileService");
        vi.mocked(readFilePreview).mockResolvedValue({
            content: '<svg xmlns="http://www.w3.org/2000/svg"/>',
            truncated: false,
        });

        await store.openFile("icons/logo.svg");

        expect(api.readFileRange).not.toHaveBeenCalled();
        const opened = store.openFiles.get("icons/logo.svg");
        expect(opened?.content).toBe(
            "data:image/svg+xml;utf8,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%2F%3E",
        );
        expect(opened?.originalContent).toBe('<svg xmlns="http://www.w3.org/2000/svg"/>');
    });

    it("keeps text files on the size-guarded text preview path", async () => {
        const store = useWorkspaceStore(),
            { readFilePreview } = await import("../composables/fileService");
        vi.mocked(readFilePreview).mockResolvedValue({ content: "hello", truncated: false });

        await store.openFile("docs/note.md");

        expect(api.readFileRange).not.toHaveBeenCalled();
        expect(store.openFiles.get("docs/note.md")?.content).toBe("hello");
    });
});

describe("workspace store external Workspace events (PLAN-0350)", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.clearAllMocks();
    });

    it("reloads an opened unmodified file after a file_changed event", async () => {
        const store = useWorkspaceStore();
        const { readFilePreview } = await import("../composables/fileService");
        store.openFiles.set("src/a.ts", {
            path: "src/a.ts",
            name: "a.ts",
            content: "old",
            originalContent: "old",
            language: "typescript",
            modified: false,
            loading: false,
        });
        store.activeFilePath = "src/a.ts";
        vi.mocked(readFilePreview).mockResolvedValue({ content: "new", truncated: false });
        mockedApi.listDirectory.mockResolvedValue({ entries: [] });

        await store.applyWorkspaceEvent({
            workspaceId: "ws-test",
            sequence: 1,
            kind: "file_changed",
            path: "src/a.ts",
            changeType: "modified",
            source: "runtime",
        });

        expect(store.openFiles.get("src/a.ts")?.content).toBe("new");
        expect(store.openFiles.get("src/a.ts")?.externalChange).toBeUndefined();
    });

    it("marks a locally modified file without overwriting its content", async () => {
        const store = useWorkspaceStore();
        store.openFiles.set("src/a.ts", {
            path: "src/a.ts",
            name: "a.ts",
            content: "local",
            originalContent: "old",
            language: "typescript",
            modified: true,
            loading: false,
        });
        await store.applyWorkspaceEvent({
            workspaceId: "ws-test",
            sequence: 3,
            kind: "file_changed",
            path: "src/a.ts",
            changeType: "modified",
            source: "runtime",
        });

        expect(store.openFiles.get("src/a.ts")?.content).toBe("local");
        expect(store.openFiles.get("src/a.ts")?.externalChange).toEqual({
            sequence: 3,
            changeType: "modified",
        });
    });
});

describe("PLAN-0582 S3a: workspace-scoped reset (S2 audit P0-1)", () => {
    it("clears open files and the active path so a workspace switch cannot save across workspaces", async () => {
        setActivePinia(createPinia());
        const store = useWorkspaceStore();
        store.openFiles.set("/notes.md", {
            path: "/notes.md",
            content: "workspace A content",
            originalContent: "workspace A content",
            modified: true,
            language: "markdown",
        });
        store.activeFilePath = "/notes.md";

        expect(store.openFiles.size).toBe(1);

        store.resetWorkspaceScoped();

        expect(store.openFiles.size).toBe(0);
        expect(store.activeFilePath).toBeNull();
        // The stale buffer is gone, so a save with the old path is a no-op — it can
        // never write workspace A's content into workspace B's same-named file.
        const writeSpy = vi.spyOn(api, "writeFile");
        await store.saveFile("/notes.md");
        expect(writeSpy).not.toHaveBeenCalled();
    });
});

describe("PLAN-0582 S3a audit P1-2: stale tree results", () => {
    it("drops a load that arrives after the workspace changed", async () => {
        setActivePinia(createPinia());
        const store = useWorkspaceStore();
        store.loadedWorkspaceId = null;
        // Simulate: a load is already in flight for the current workspace, then the
        // user switches (reset clears loadedWorkspaceId) and the stale result lands.
        const pending = Promise.resolve([{ name: "from-a.md", path: "from-a.md", type: "file" }]);
        mockedApi.listDirectory.mockReturnValueOnce(pending as never);
        const first = store.loadTree();
        store.resetWorkspaceScoped();
        await first;

        // The stale payload must not be painted for the new workspace.
        expect(store.loadedWorkspaceId).toBeNull();
        expect(store.fileTree).toEqual([]);
    });
});

describe("task-1751 P2: tree context gating", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.clearAllMocks();
    });

    it("does not probe list_directory while the route has no visible tree", async () => {
        const store = useWorkspaceStore();
        store.closeTreeContext();

        await store.loadTree();

        expect(mockedApi.listDirectory).not.toHaveBeenCalled();
        expect(store.treeError).toBeNull();
    });

    it("drops an in-flight failure after the tree context closes", async () => {
        const store = useWorkspaceStore();
        let reject!: (reason: unknown) => void;
        mockedApi.listDirectory.mockReturnValueOnce(
            new Promise((_resolve, rejectPromise) => {
                reject = rejectPromise;
            }) as never,
        );

        const loading = store.loadTree();
        await Promise.resolve();
        store.closeTreeContext();
        reject(problemError(503, "RUNTIME_UNAVAILABLE"));
        await loading;

        expect(store.treeError).toBeNull();
        expect(store.treeErrorKind).toBe("other");
        expect(store.fileTree).toEqual([]);
    });
});

describe("PLAN-0557/BL-109: tree failure category drives the visible copy", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.clearAllMocks();
    });

    it("classifies a runtime outage and keeps the mapped copy", async () => {
        mockedApi.listDirectory.mockRejectedValueOnce(problemError(503, "RUNTIME_UNAVAILABLE"));
        const store = useWorkspaceStore();
        await store.loadTree();

        expect(store.treeErrorKind).toBe("runtime");
        expect(store.treeError).toContain("工作区执行服务未就绪");
    });

    it("classifies a missing tool separately from a runtime outage", async () => {
        mockedApi.listDirectory.mockRejectedValueOnce(problemError(400, "UNKNOWN_TOOL"));
        const store = useWorkspaceStore();
        await store.loadTree();

        expect(store.treeErrorKind).toBe("tool");
        expect(store.treeError).toContain("工具不存在");
        expect(store.treeError).not.toContain("运行时");
    });

    it("falls back to other and keeps the raw detail for unmapped failures", async () => {
        mockedApi.listDirectory.mockRejectedValueOnce(new Error("boom"));
        const store = useWorkspaceStore();
        await store.loadTree();

        expect(store.treeErrorKind).toBe("other");
        expect(store.treeError).toContain("boom");
    });

    it("resets the category once the load succeeds again", async () => {
        mockedApi.listDirectory.mockRejectedValueOnce(problemError(503, "RUNTIME_UNAVAILABLE"));
        const store = useWorkspaceStore();
        await store.loadTree();
        expect(store.treeErrorKind).toBe("runtime");

        mockedApi.listDirectory.mockResolvedValueOnce({ entries: [] } as never);
        await store.loadTree();

        expect(store.treeError).toBeNull();
        expect(store.treeErrorKind).toBe("other");
    });
});

describe("classifyTreeErrorCode", () => {
    it("maps the runtime family to runtime", () => {
        for (const code of [
            "RUNTIME_ERROR",
            "RUNTIME_UNAVAILABLE",
            "MCP_STREAM_UNAVAILABLE",
            "MCP_DISCONNECT_UNAVAILABLE",
            "CAPABILITY_UNAVAILABLE",
        ]) {
            expect(classifyTreeErrorCode(code)).toBe("runtime");
        }
    });

    it("maps UNKNOWN_TOOL to tool", () => {
        expect(classifyTreeErrorCode("UNKNOWN_TOOL")).toBe("tool");
    });

    it("maps unknown or empty codes to other", () => {
        expect(classifyTreeErrorCode("SOMETHING_ELSE")).toBe("other");
        expect(classifyTreeErrorCode(undefined)).toBe("other");
        expect(classifyTreeErrorCode(null)).toBe("other");
    });
});
