import { api, apiPost } from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { classifyFileOpReason } from "../lib/fileOpError";
import {
    MAX_WORKSPACE_FILE_BYTES,
    type WorkspaceStoreState,
    type WorkspaceTreeMarks,
} from "./workspaceStoreTypes";
import type { WorkspaceFileActions } from "./workspaceFileActions";
import type { WorkspaceTreeActions } from "./workspaceTreeActions";
import { isTextualFile } from "./workspaceUploadModel";

/** 节点/上传动作的依赖：state + 树级动作 + 文件级动作（单向链，反向零引用）。 */
interface WorkspaceNodeUploadActionsDeps {
    state: WorkspaceStoreState;
    marks: WorkspaceTreeMarks;
    tree: WorkspaceTreeActions;
    files: WorkspaceFileActions;
}

export type WorkspaceNodeUploadActions = ReturnType<typeof createWorkspaceNodeUploadActions>;

/**
 * 节点与上传动作：新建/删除/改名/移动/复制/建目录、导入队列与执行上传、工作区切换的自清。
 *
 * <p>单向依赖：本模块只吃文件级 / 树级动作；`resetWorkspaceScoped` 只依赖 `setTreeError`
 * 与 state，靠显式入参传依赖，不跨模块回指。</p>
 */
export function createWorkspaceNodeUploadActions(deps: WorkspaceNodeUploadActionsDeps) {
    const { loadedWorkspaceId, loadedRootId } = deps.marks;
    const {
        defaultWorkingRootId,
        openFiles,
        openOutcomes,
        activeFileKey,
        activeFilePath,
        activeFileRootId,
        activeDirRootId,
        expandedPaths,
        fileOpError,
        expandedRootIds,
        collapsedRootIds,
        rootTrees,
        showImportDialog,
        uploadQueue,
    } = deps.state;
    const { refreshAfterMutation, requireWorkspaceId, setTreeError, messageOf, humanizeFileError } =
        deps.tree;
    const { ensureWritable, fileKey, closeFile, setFileOpError } = deps.files;

    async function deleteNode(path: string, rootId?: string): Promise<boolean> {
        if (!ensureWritable()) return false;
        const owningRootId = rootId ?? defaultWorkingRootId.value ?? undefined;
        try {
            await (owningRootId
                ? api.deleteFile(path, requireWorkspaceId(), owningRootId)
                : api.deleteFile(path, requireWorkspaceId()));
            closeFile(path, owningRootId);
            const slash = path.lastIndexOf("/");
            await refreshAfterMutation(slash >= 0 ? path.substring(0, slash) : "", owningRootId);
            return true;
        } catch (e) {
            const message = humanizeFileError(e, "删除失败"),
                { reason, code } = classifyFileOpReason(e);
            setFileOpError({ kind: "delete", path, reason, code }, message);
            logger.warn("Delete failed: " + message);
            return false;
        }
    }

    async function createFile(parentDir: string, name: string, rootId?: string): Promise<boolean> {
        if (!ensureWritable()) return false;
        const fullPath = parentDir ? `${parentDir}/${name}` : name,
            owningRootId = rootId ?? defaultWorkingRootId.value ?? undefined;
        try {
            await (owningRootId
                ? api.writeFile(fullPath, "", requireWorkspaceId(), owningRootId)
                : api.writeFile(fullPath, "", requireWorkspaceId()));
            await refreshAfterMutation(parentDir, owningRootId);
            return true;
        } catch (e) {
            const message = humanizeFileError(e, "创建文件失败"),
                { reason, code } = classifyFileOpReason(e);
            setFileOpError({ kind: "create", path: fullPath, reason, code }, message);
            logger.warn("Create file failed: " + message);
            return false;
        }
    }

    async function renameNode(oldPath: string, newName: string, rootId?: string): Promise<boolean> {
        const trimmed = newName.trim();
        if (!trimmed || trimmed.includes("/")) {
            // 校验拒绝也是「文件级」的（树没事），而且原文是英文硬编码 ⇒ 只给原因枚举。
            setFileOpError(
                { kind: "rename", path: oldPath, reason: "invalidName", code: null },
                "Invalid name: must be non-empty and contain no path separators",
            );
            return false;
        }
        const slash = oldPath.lastIndexOf("/"),
            newPath = slash >= 0 ? `${oldPath.substring(0, slash + 1)}${trimmed}` : trimmed;
        if (newPath === oldPath) return true;
        const owningRootId = rootId ?? defaultWorkingRootId.value ?? undefined;
        try {
            await (owningRootId
                ? api.moveFile(oldPath, newPath, requireWorkspaceId(), owningRootId)
                : api.moveFile(oldPath, newPath, requireWorkspaceId()));
            const oldKey = fileKey(owningRootId, oldPath),
                file = openFiles.value.get(oldKey);
            if (file) {
                openFiles.value.delete(oldKey);
                file.path = newPath;
                file.name = trimmed;
                openFiles.value.set(fileKey(owningRootId, newPath), file);
                if (
                    activeFileKey.value === oldKey ||
                    (!activeFileKey.value && activeFilePath.value === oldPath)
                ) {
                    activeFilePath.value = newPath;
                    activeFileRootId.value = owningRootId ?? null;
                    activeFileKey.value = fileKey(owningRootId, newPath);
                }
            }
            await refreshAfterMutation(slash >= 0 ? oldPath.substring(0, slash) : "", owningRootId);
            return true;
        } catch (e) {
            const message = messageOf(e),
                { reason, code } = classifyFileOpReason(e);
            setFileOpError(
                { kind: "rename", path: oldPath, reason, code },
                `Failed to rename: ${message}`,
            );
            logger.warn("Rename failed: " + message);
            return false;
        }
    }

    async function moveNode(from: string, toDir: string, rootId?: string): Promise<boolean> {
        const name = from.split("/").pop() || from,
            to = toDir ? `${toDir}/${name}` : name;
        if (to === from) return true;
        const owningRootId = rootId ?? defaultWorkingRootId.value ?? undefined;
        try {
            await (owningRootId
                ? api.moveFile(from, to, requireWorkspaceId(), owningRootId)
                : api.moveFile(from, to, requireWorkspaceId()));
            closeFile(from, owningRootId);
            await refreshAfterMutation(toDir, owningRootId);
            return true;
        } catch (e) {
            const message = messageOf(e),
                { reason, code } = classifyFileOpReason(e);
            setFileOpError(
                { kind: "move", path: from, reason, code },
                `Failed to move: ${message}`,
            );
            logger.warn("Move failed: " + message);
            return false;
        }
    }

    async function duplicateNode(path: string, rootId?: string): Promise<boolean> {
        const slash = path.lastIndexOf("/"),
            dir = slash >= 0 ? path.substring(0, slash) : "",
            base = slash >= 0 ? path.substring(slash + 1) : path,
            dot = base.lastIndexOf("."),
            copyName =
                dot > 0 ? `${base.substring(0, dot)}-copy${base.substring(dot)}` : `${base}-copy`,
            to = dir ? `${dir}/${copyName}` : copyName;
        const owningRootId = rootId ?? defaultWorkingRootId.value ?? undefined;
        try {
            const wsId = requireWorkspaceId();
            await api.copyFile(path, to, { workspaceId: wsId, rootId: owningRootId });
            await refreshAfterMutation(dir, owningRootId);
            return true;
        } catch (e) {
            const message = messageOf(e),
                { reason, code } = classifyFileOpReason(e);
            setFileOpError(
                { kind: "duplicate", path, reason, code },
                `Failed to duplicate: ${message}`,
            );
            logger.warn("Duplicate failed: " + message);
            return false;
        }
    }

    async function createDirectory(
        parentDir: string,
        name: string,
        rootId?: string,
    ): Promise<boolean> {
        const trimmed = name.trim();
        if (!trimmed || trimmed.includes("/")) {
            setFileOpError(
                { kind: "mkdir", path: parentDir || null, reason: "invalidName", code: null },
                "Invalid directory name: must be non-empty and contain no path separators",
            );
            return false;
        }
        const fullPath = parentDir ? `${parentDir}/${trimmed}` : trimmed,
            owningRootId = rootId ?? defaultWorkingRootId.value ?? undefined;
        try {
            await (owningRootId
                ? api.createDirectory(fullPath, requireWorkspaceId(), owningRootId)
                : api.createDirectory(fullPath, requireWorkspaceId()));
            await refreshAfterMutation(parentDir, owningRootId);
            return true;
        } catch (e) {
            const message = messageOf(e),
                { reason, code } = classifyFileOpReason(e);
            setFileOpError(
                { kind: "mkdir", path: fullPath, reason, code },
                `Failed to create directory: ${message}`,
            );
            logger.warn("Create directory failed: " + message);
            return false;
        }
    }

    function openImportDialog() {
        if (!ensureWritable()) return;
        showImportDialog.value = true;
    }
    function closeImportDialog() {
        showImportDialog.value = false;
        uploadQueue.value = [];
    }

    function addToUploadQueue(files: File[]) {
        if (!ensureWritable()) return;
        for (const file of files) {
            uploadQueue.value.push({
                file,
                name: file.name,
                size: file.size,
                status: "pending",
                targetPath: file.name,
            });
        }
    }

    function removeFromUploadQueue(index: number) {
        uploadQueue.value.splice(index, 1);
    }

    async function executeUpload(targetDir: string, splitPreference?: boolean, rootId?: string) {
        if (!ensureWritable()) return;
        const owningRootId = rootId ?? defaultWorkingRootId.value ?? undefined;
        for (const item of uploadQueue.value) {
            if (item.status === "cancelled") continue;
            if (item.size > MAX_WORKSPACE_FILE_BYTES) {
                item.status = "error";
                item.error = "PAYLOAD_TOO_LARGE: Workspace file exceeds the 64 MiB file-tool limit";
                continue;
            }
            item.status = "uploading";
            try {
                const isLargePdf =
                    item.name.toLowerCase().endsWith(".pdf") && item.size > 10 * 1024 * 1024;
                if (isLargePdf && splitPreference) {
                    const formData = new FormData();
                    formData.append("file", item.file);
                    formData.append("splitPreference", "true");
                    await apiPost(
                        `/api/v1/workspaces/${requireWorkspaceId()}/files/upload`,
                        formData,
                    );
                } else if (isTextualFile(item.file)) {
                    const text = await item.file.text(),
                        fullPath = targetDir ? `${targetDir}/${item.name}` : item.name;
                    await (owningRootId
                        ? api.writeFile(fullPath, text, requireWorkspaceId(), owningRootId)
                        : api.writeFile(fullPath, text, requireWorkspaceId()));
                } else {
                    // Binary files must preserve raw bytes: route through the CP upload
                    // proxy (POST /api/v1/workspaces/{workspaceId}/files/upload), which
                    // forwards the body to the
                    // Runtime binary write endpoint. UTF-8 text() decode would corrupt them.
                    const formData = new FormData();
                    formData.append("file", item.file);
                    await apiPost(
                        `/api/v1/workspaces/${requireWorkspaceId()}/files/upload`,
                        formData,
                    );
                }
                item.status = "done";
            } catch (e) {
                item.status = "error";
                item.error = (e as Error).message;
            }
        }
        await refreshAfterMutation(undefined, owningRootId);
    }

    async function splitPdf(path: string) {
        // the CP /api/v1/files/split-pdf route does not
        // exist (openapi drift). Fail closed instead of letting the request 404.
        setFileOpError(
            { kind: "splitPdf", path, reason: "unavailable", code: null },
            "PDF splitting is temporarily unavailable: the backend endpoint is not deployed.",
        );
        logger.warn(
            "splitPdf requested but /api/v1/files/split-pdf has no CP implementation: " + path,
        );
    }

    /**
     * `openFiles` / `activeFilePath` are global
     * singletons. Without this reset, switching to workspace B keeps workspace
     * A's editor buffer and active path reachable, and `saveFile` would then
     * write A's content to B's same-named file. Called on every workspace change.
     */
    function resetWorkspaceScoped() {
        openFiles.value = new Map();
        activeFileKey.value = null;
        activeFileRootId.value = null;
        activeFilePath.value = null;
        activeDirRootId.value = null;
        expandedPaths.value = new Set();
        setTreeError(null);
        fileOpError.value = null;
        openOutcomes.value = new Map();
        loadedWorkspaceId.value = null;
        loadedRootId.value = null;
        // root grouping is workspace-scoped too — a stale secondary root
        // tree must not leak into the next workspace's groups.
        expandedRootIds.value = new Set();
        collapsedRootIds.value = new Set();
        rootTrees.value = new Map();
        // `loadTreePending` is intentionally kept: a request queued while the previous
        // workspace was loading is drained for whatever workspace is current then.
    }

    return {
        deleteNode,
        createFile,
        renameNode,
        moveNode,
        duplicateNode,
        createDirectory,
        openImportDialog,
        closeImportDialog,
        addToUploadQueue,
        removeFromUploadQueue,
        executeUpload,
        splitPdf,
        resetWorkspaceScoped,
    };
}
