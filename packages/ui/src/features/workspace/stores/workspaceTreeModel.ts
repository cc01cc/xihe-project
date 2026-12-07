import type { ApiWorkspaceRoot } from "../../../composables/api";
import type { FileNode } from "../../../types";

export function detectLanguage(path: string): string {
    const ext = path.split(".").pop()?.toLowerCase() || "";
    const map: Record<string, string> = {
        ts: "typescript",
        tsx: "typescript",
        js: "javascript",
        jsx: "javascript",
        py: "python",
        rs: "rust",
        java: "java",
        go: "go",
        vue: "vue",
        svelte: "svelte",
        html: "html",
        css: "css",
        json: "json",
        yaml: "yaml",
        yml: "yaml",
        md: "markdown",
        sql: "sql",
        xml: "xml",
        sh: "shell",
        bash: "shell",
        toml: "toml",
        c: "c",
        cpp: "cpp",
        h: "c",
    };
    return map[ext] || "plaintext";
}

export function detectMimeType(name: string): string {
    const ext = name.split(".").pop()?.toLowerCase() || "";
    const map: Record<string, string> = {
        md: "text/markdown",
        pdf: "application/pdf",
        ts: "text/typescript",
        tsx: "text/typescript",
        js: "text/javascript",
        py: "text/x-python",
        rs: "text/x-rust",
        vue: "text/html",
        json: "application/json",
        yaml: "text/yaml",
        png: "image/png",
        jpg: "image/jpeg",
        jpeg: "image/jpeg",
        gif: "image/gif",
        svg: "image/svg+xml",
        webp: "image/webp",
        txt: "text/plain",
        csv: "text/csv",
        log: "text/plain",
    };
    return map[ext] || "application/octet-stream";
}

/** 运行产物文件不进树（.xihe-* 运行时状态、容器运行时日志）。 */
export function isRuntimeArtifact(name: string): boolean {
    return name.startsWith(".xihe-") || /^container-runtime\.log(?:\..*)?$/.test(name);
}

/** 运行产物目录不进树；空 `logs` 目录隐藏是既有裁定。 */
export const RUNTIME_ARTIFACT_DIRS: readonly string[] = ["logs"];

export function isRuntimeArtifactDir(name: string): boolean {
    return RUNTIME_ARTIFACT_DIRS.includes(name);
}

/** VCS 内部目录不进树；worktree 的 .git 文件仍可见。 */
export const VCS_INTERNAL_DIRS: readonly string[] = [".git"];

export function isVcsInternalDir(name: string, isDir: boolean): boolean {
    return isDir && VCS_INTERNAL_DIRS.includes(name);
}

export function isDotfileName(name: string): boolean {
    return name.startsWith(".");
}

export function isEmptyDirectoryNode(node: Pick<FileNode, "type" | "children">): boolean {
    return node.type === "directory" && (node.children?.length ?? 0) === 0;
}

export function isHiddenTreeEntry(entry: { name: string; type: "file" | "directory" }): boolean {
    return (
        isRuntimeArtifact(entry.name) || isVcsInternalDir(entry.name, entry.type === "directory")
    );
}

/** 同层排序：普通条目在前、dotfile 在后，各组内按名称升序。 */
export function compareTreeEntries(left: { name: string }, right: { name: string }): number {
    const leftDotfile = isDotfileName(left.name),
        rightDotfile = isDotfileName(right.name);
    if (leftDotfile !== rightDotfile) return leftDotfile ? 1 : -1;
    return left.name.localeCompare(right.name);
}

export interface RootTreeState {
    nodes: FileNode[];
    loaded: boolean;
    loading: boolean;
    error: string | null;
}

export function emptyRootTreeState(): RootTreeState {
    return { nodes: [], loaded: false, loading: false, error: null };
}

/** Relative paths are only unique inside one declared root. */
export function openFileKey(
    rootId: string | null | undefined,
    path: string,
    defaultRootId?: string | null,
): string {
    if (!rootId || rootId === defaultRootId) return path;
    return `${rootId}\u0000${path}`;
}

/**
 * When the parent is the Workspace default root, the wire path of any nested
 * declared root is workspace-relative, so that subtree must not be mounted a
 * second time under the parent group.
 */
export function pruneNestedRootNodes(
    nodes: FileNode[],
    parentRootId: string | null,
    roots: readonly ApiWorkspaceRoot[],
): FileNode[] {
    const parent = roots.find((root) => root.id === parentRootId);
    if (!parent || parent.path) return nodes;
    const nested = new Set(
        roots
            .filter((root) => root.id !== parent.id && !!root.path)
            .map((root) => (root.path ?? "").replace(/\\/g, "/").replace(/^\/+|\/+$/g, "")),
    );
    if (nested.size === 0) return nodes;
    const walk = (input: FileNode[], prefix: string): FileNode[] =>
        input.flatMap((node) => {
            const path = prefix ? `${prefix}/${node.name}` : node.name;
            if (nested.has(path)) return [];
            const children = node.children ? walk(node.children, path) : undefined;
            return [{ ...node, ...(children ? { children } : {}) }];
        });
    return walk(nodes, "");
}
