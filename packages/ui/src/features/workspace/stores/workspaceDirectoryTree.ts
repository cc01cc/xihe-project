import { api } from "../../../composables/api";
import type { FileNode } from "../../../types";
import {
    compareTreeEntries,
    detectMimeType,
    isHiddenTreeEntry,
    isRuntimeArtifactDir,
} from "./workspaceTreeModel";

export interface DirectoryTreeOptions {
    dirPath: string;
    rootId?: string;
    workspaceId: string;
    isClosed: () => boolean;
}

/** Recursively list one declared root; Runtime resolves the root, never the UI. */
export async function fetchWorkspaceDirectoryTree(
    options: DirectoryTreeOptions,
): Promise<FileNode[]> {
    const { dirPath, rootId, workspaceId, isClosed } = options;
    if (isClosed()) return [];
    const nodes: FileNode[] = [];
    const res = await api.listDirectory(dirPath, workspaceId, rootId);
    if (isClosed()) return [];
    const entries = (res?.entries ?? []).filter((entry: any) => !isHiddenTreeEntry(entry));
    const dirs = entries
            .filter((entry: any) => entry.type === "directory")
            .sort(compareTreeEntries),
        files = entries.filter((entry: any) => entry.type === "file").sort(compareTreeEntries);
    for (const dir of dirs) {
        if (isClosed()) return [];
        const childPath = dirPath ? `${dirPath}/${dir.name}` : dir.name,
            children = await fetchWorkspaceDirectoryTree({
                ...options,
                dirPath: childPath,
            });
        if (isClosed()) return [];
        if (isRuntimeArtifactDir(dir.name) && children.length === 0) continue;
        nodes.push({
            name: dir.name,
            path: childPath,
            type: "directory",
            children,
        });
    }
    for (const file of files) {
        const filePath = dirPath ? `${dirPath}/${file.name}` : file.name;
        nodes.push({
            name: file.name,
            path: filePath,
            type: "file",
            size: file.size,
            modified: file.modified,
            mimeType: detectMimeType(file.name),
        });
    }
    return nodes;
}
