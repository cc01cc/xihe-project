import { api } from "../../../composables/api";
import type { OpenFile, WorkspaceEvent } from "../../../types";
import { readFilePreview } from "../composables/fileService";
import { EventKeys } from "../chat/eventKeys";
import { classifyFileOpReason, type FileOpError } from "../lib/fileOpError";
import { classifyOpenOutcome, isOpenFailure } from "../lib/openOutcome";
import type { useAuthStore } from "../../../stores/auth";
import type { useSessionStore } from "../../../stores/session";
import { detectLanguage, detectMimeType, openFileKey } from "./workspaceTreeModel";
import { IMAGE_PREVIEW_EXTENSIONS, type WorkspaceStoreState } from "./workspaceStoreTypes";
import type { WorkspaceTreeActions } from "./workspaceTreeActions";

/** 文件级动作的依赖：同一批 state + 树级动作 + 两个跨层 store（具体类型，不用 `unknown`）。 */
interface WorkspaceFileActionsDeps {
    state: WorkspaceStoreState;
    tree: WorkspaceTreeActions;
    authStore: ReturnType<typeof useAuthStore>;
    sessionStore: ReturnType<typeof useSessionStore>;
}

/** 文件级动作的对外形状：节点动作按需取用其中函数。 */
export type WorkspaceFileActions = ReturnType<typeof createWorkspaceFileActions>;

/**
 * 文件级动作：打开/关闭/保存/重载、打开结果三分流、Workspace SSE 事件落地。
 *
 * <p>互递归的 `openFile ↔ reloadOpenFile ↔ applyWorkspaceEvent` 全在本模块；
 * 只单向依赖树级动作（`tree`），树级动作不引用本模块。</p>
 */
export function createWorkspaceFileActions(deps: WorkspaceFileActionsDeps) {
    const { authStore, sessionStore } = deps;
    const {
        defaultWorkingRootId,
        openFiles,
        openOutcomes,
        activeFileKey,
        activeFileRootId,
        activeFilePath,
        activeDirPath,
        activeDirRootId,
        openFileList,
        treeError,
        treeErrorKind,
        errorScope,
        fileOpError,
        sessionId,
        rootTrees,
    } = deps.state;
    const {
        requireWorkspaceId,
        messageOf,
        humanizeFileError,
        findFileSize,
        refreshAfterMutation,
        refreshRootTree,
        expandPathChain,
        expandPathDirs,
    } = deps.tree;

    /** VIEWER is read-only; CP remains authoritative. */
    function ensureWritable(): boolean {
        if (authStore.canWriteWorkspace) return true;
        // 只读拒绝是**文件级**语义（没有对象、也不是「树加载」）⇒ 走文件通道，
        // 面板不再把「这个工作区不能改」渲染成「文件树加载失败」。
        setFileOpError(
            { kind: "readonly", path: null, reason: "other", code: null },
            "当前工作区为只读（VIEWER），无法修改内容",
        );
        return false;
    }

    /** Default-root files keep the bare path; every other root is namespaced by rootId. */
    function fileKey(rootId: string | null | undefined, path: string): string {
        return openFileKey(rootId, path, defaultWorkingRootId.value);
    }

    /**
     * 文件级故障的唯一写入口。**仍然写 `treeError`** —— 那是 `FileNodeMenu`
     * 行内错误与既有用例沿用的「最后一次失败的可读消息」通道；本卡拆的是**显示位**，
     * 不是消息面（否则菜单里的报错会退化成英文兜底句）。
     */
    function setFileOpError(op: FileOpError, legacyMessage: string) {
        treeError.value = legacyMessage;
        treeErrorKind.value = "other";
        errorScope.value = "file";
        fileOpError.value = op;
    }

    /** 文件级提示的显式清除（用户点「关闭」/ 下一次打开成功 / 工作区切换）。 */
    function clearFileOpError() {
        if (!fileOpError.value) return;
        fileOpError.value = null;
        if (errorScope.value === "file") {
            treeError.value = null;
            treeErrorKind.value = "other";
            errorScope.value = null;
        }
    }

    function resolveOpenFileKey(path: string, rootId?: string | null): string | null {
        if (rootId) return fileKey(rootId, path);
        if (activeFilePath.value === path && activeFileKey.value) return activeFileKey.value;
        const match = Array.from(openFiles.value.values()).find((file) => file.path === path);
        return match ? fileKey(match.rootId, match.path) : null;
    }

    /**
     * 定位到 `path`（文件）：展开它的**祖先目录链**并（若已打开）设为当前文件。
     *
     * <p>定位到文件时只展开**祖先目录**：`expandedPaths` 名义上是「展开的目录集合」，
     * 文件永远没有子项（`TreeNodeList.vue:150` 要求 `node.children`
     * 存在才渲染子级）⇒ 把文件路径本身加进去对渲染零影响，却会让人以为文件也可展开。
     * 因此用 `includeSelf: false`：只加祖先目录。</p>
     */
    function highlightFile(path: string) {
        expandPathChain(path, false);
        activeDirPath.value = null;
        activeDirRootId.value = null;
        const match = Array.from(openFiles.value.values()).find((file) => file.path === path);
        if (match) {
            activeFileKey.value = fileKey(match.rootId, match.path);
            activeFilePath.value = path;
            activeFileRootId.value = match.rootId ?? null;
        }
    }

    /**
     **打开目录** = 定位到该目录（展开它自己 + 标记它）。
     *
     * <p>产品上原本没有「打开目录」这个动作（`TreeNodeList.vue` 的 `handleSelect` 对目录
     * 直接 return，只走 reka 的展开/收起），于是目录在树上永远不高亮。用户原话是「打开了某个
     * 文件**或目录**时…进行高亮」⇒ 目录这半不能记为「不适用」。</p>
     *
     * <p><b>不展开其子项</b>：`includeSelf: true` 只到目录本身为止（`limit = parts.length`），
     * 子项留给详情页。**与 `activeFilePath` 互斥**：开目录清文件、开文件清目录，
     * 否则树上会同时亮两行。</p>
     */
    function openDirectory(path: string, rootId?: string) {
        expandPathChain(path, true);
        activeFilePath.value = null;
        activeFileKey.value = null;
        activeFileRootId.value = null;
        activeDirPath.value = path;
        activeDirRootId.value = rootId ?? defaultWorkingRootId.value ?? null;
    }

    /**
     * `rootId` is the stable scope. Omitted uses the Workspace default
     * root, never a positional root or a path-derived guess.
     */
    async function openFile(path: string, rootId?: string) {
        // **用户手动开文件必须定位到树里**。
        // Agent 读文件与用户点树 / 点 tab 都走本函数：打开深层文件必须展开祖先，
        // 否则用户在树里看不到自己的位置。
        // 放在**最前面**：连「已经打开、只切 active」这条早退路径也要定位（切 tab 同样需要）。
        const owningRootId = rootId ?? defaultWorkingRootId.value ?? undefined,
            key = fileKey(owningRootId, path);
        highlightFile(path);
        if (openFiles.value.has(key)) {
            activeFileKey.value = key;
            activeFilePath.value = path;
            activeFileRootId.value = owningRootId ?? null;
            return;
        }
        // 新的打开尝试开始 ⇒ 上一条文件级红条是陈旧的，先收掉（成功时更不该留着）。
        clearFileOpError();
        // 打开尝试开始 ⇒ 该 path 上一条结论也陈旧了（带着「读不到」的结论会标到
        // 新一次尝试上，用户会看到「没权限」而其实这次读到了）。
        openOutcomes.value.delete(key);
        const preview = (size: number | undefined) =>
            owningRootId
                ? readFilePreview(path, size, requireWorkspaceId(), owningRootId)
                : readFilePreview(path, size, requireWorkspaceId());
        // `size` 提到 try 之外 —— catch 里的三态判定（①/③ 的分叉）需要它。
        // 它只是 `findFileSize` 在树里的读数（可能 undefined），不是权威。
        const size = findFileSize(path, owningRootId);
        try {
            const name = path.split("/").pop() || path,
                ext = name.split(".").pop()?.toLowerCase() || "";
            // images land as data URLs so FileEditor's ImagePreview
            // branch is reachable. svg is text — read via the guarded text path and
            // wrap as a utf8 data URL; raster images use the binary-safe tool.
            if (ext === "svg") {
                const res = await preview(size),
                    svg: OpenFile = {
                        path,
                        ...(owningRootId ? { rootId: owningRootId } : {}),
                        name,
                        content: `data:image/svg+xml;utf8,${encodeURIComponent(res.content)}`,
                        originalContent: res.content,
                        language: detectLanguage(path),
                        modified: false,
                        loading: false,
                        truncated: res.truncated,
                    };
                openFiles.value.set(key, svg);
                activeFileKey.value = key;
                activeFilePath.value = path;
                activeFileRootId.value = owningRootId ?? null;
                openOutcomes.value.set(key, classifyOpenOutcome(size, null, res.truncated));
                return;
            }
            if (IMAGE_PREVIEW_EXTENSIONS.has(ext)) {
                const binary = owningRootId
                    ? await api.readFileRange(
                          path,
                          requireWorkspaceId(),
                          undefined,
                          undefined,
                          owningRootId,
                      )
                    : await api.readFileRange(path, requireWorkspaceId());
                if (!binary.is_binary) {
                    throw new Error("not a binary file");
                }
                const image: OpenFile = {
                    path,
                    ...(owningRootId ? { rootId: owningRootId } : {}),
                    name,
                    content: `data:${detectMimeType(name)};base64,${binary.content}`,
                    originalContent: "",
                    language: detectLanguage(path),
                    modified: false,
                    loading: false,
                    truncated: false,
                };
                openFiles.value.set(key, image);
                activeFileKey.value = key;
                activeFilePath.value = path;
                activeFileRootId.value = owningRootId ?? null;
                // 图片走二进制读取，永远不截断 ⇒ content（拿到了完整内容）。
                openOutcomes.value.set(key, classifyOpenOutcome(size, null, false));
                return;
            }
            const res = await preview(size),
                file: OpenFile = {
                    path,
                    ...(owningRootId ? { rootId: owningRootId } : {}),
                    name,
                    content: res.content,
                    originalContent: res.content,
                    language: detectLanguage(path),
                    modified: false,
                    loading: false,
                    truncated: res.truncated,
                };
            openFiles.value.set(key, file);
            activeFileKey.value = key;
            activeFilePath.value = path;
            activeFileRootId.value = owningRootId ?? null;
            // 三态判据的唯一落点。`res.truncated` 是**实际给了多少**的证据，
            // 比用 size 猜区间权威（小文件也可能被预算截住）。
            openOutcomes.value.set(key, classifyOpenOutcome(size, null, res.truncated));
        } catch (e) {
            // 打开**单个**文件失败不是「文件树加载失败」—— 树还在，别的文件照常能开。
            // 点名对象（文件名）+ 原因，走文件级通道。
            const { reason, code } = classifyFileOpReason(e);
            // **先判这次打开给了用户什么**，再决定怎么呈现。
            // ① 不可解析 ⇒ 元信息页 + 「此格式不能预览」（不是错误）；
            // ② 太大 ⇒ 元信息 + 前 N 字节（不是错误）；
            // ③ 读不到 ⇒ **保持错误态**，元信息标「不可信」。
            // 这里是 ①/③ 的分叉点：`classifyFileOpReason` 已把二进制判成 `binary`，
            // 所以 ① 不是「分类缺失」，只是呈现方式不同。
            const outcome = classifyOpenOutcome(size, { reason, code });
            openOutcomes.value.set(key, outcome);
            if (outcome.state === "unparsable") {
                // ① 不可解析：**真的把它打开**，只是正文为空。
                // 不走 catch 的红条（`Failed to open`）⇒ 用户读到的会是「打不开」，
                // 而事实是「文件在那儿，只是不能按文本预览」。开一个空壳条目，编辑器才能把
                // 元信息页渲染出来（这是呈现问题，不是分类缺失）。
                const stub: OpenFile = {
                    path,
                    ...(owningRootId ? { rootId: owningRootId } : {}),
                    name: path.split("/").pop() || path,
                    content: "",
                    originalContent: "",
                    language: detectLanguage(path),
                    modified: false,
                    loading: false,
                    truncated: false,
                };
                openFiles.value.set(key, stub);
                activeFileKey.value = key;
                activeFilePath.value = path;
                activeFileRootId.value = owningRootId ?? null;
            } else {
                // ③ 读不到：**没有东西可给** ⇒ 停在错误态（红条），别开空壳（那是假装有文件）。
                // `isOpenFailure` 是唯一判据点；此处不重新推导条件。
                if (isOpenFailure(outcome)) {
                    setFileOpError(
                        { kind: "open", path, reason, code },
                        `Failed to open ${path}: ${messageOf(e)}`,
                    );
                }
            }
        }
    }

    function closeFile(path: string, rootId?: string) {
        const key = resolveOpenFileKey(path, rootId);
        if (!key) return;
        openFiles.value.delete(key);
        openOutcomes.value.delete(key);
        if (activeFileKey.value === key) {
            const remaining = openFileList.value;
            const last = remaining.length > 0 ? remaining[remaining.length - 1] : null;
            activeFileKey.value = last ? fileKey(last.rootId, last.path) : null;
            activeFilePath.value = last?.path ?? null;
            activeFileRootId.value = last?.rootId ?? null;
        }
    }

    function updateFileContent(path: string, content: string, rootId?: string) {
        const key = resolveOpenFileKey(path, rootId);
        const file = key ? openFiles.value.get(key) : undefined;
        if (file) {
            openFiles.value.set(key as string, {
                ...file,
                content,
                modified: content !== file.originalContent,
            });
        }
    }

    async function saveFile(path: string, rootId?: string) {
        if (!ensureWritable()) return;
        const key = resolveOpenFileKey(path, rootId);
        const file = key ? openFiles.value.get(key) : undefined;
        if (!file || !file.modified) return;
        const owningRootId = file.rootId;
        try {
            await (owningRootId
                ? api.writeFile(path, file.content, requireWorkspaceId(), owningRootId)
                : api.writeFile(path, file.content, requireWorkspaceId()));
            openFiles.value.set(key as string, {
                ...file,
                originalContent: file.content,
                modified: false,
                externalChange: undefined,
            });
        } catch (e) {
            const { reason, code } = classifyFileOpReason(e);
            setFileOpError(
                { kind: "save", path, reason, code },
                humanizeFileError(e, `保存 ${path} 失败`),
            );
        }
    }

    async function reloadOpenFile(path: string, rootId?: string) {
        const key = resolveOpenFileKey(path, rootId);
        if (!key || !openFiles.value.has(key)) return;
        const file = openFiles.value.get(key);
        const previousActivePath = activeFilePath.value;
        const previousActiveRootId = activeFileRootId.value;
        closeFile(path, rootId ?? file?.rootId);
        await openFile(path, rootId ?? file?.rootId);
        if (
            previousActivePath &&
            previousActivePath !== path &&
            previousActiveRootId &&
            openFiles.value.has(fileKey(previousActiveRootId, previousActivePath))
        ) {
            activeFilePath.value = previousActivePath;
            activeFileRootId.value = previousActiveRootId;
            activeFileKey.value = fileKey(previousActiveRootId, previousActivePath);
        }
    }

    async function reloadUnmodifiedOpenFiles() {
        for (const file of Array.from(openFiles.value.values())) {
            if (!file.modified) await reloadOpenFile(file.path, file.rootId);
        }
    }

    /** Apply a Workspace SSE hint without treating the event stream as file data. */
    async function applyWorkspaceEvent(event: WorkspaceEvent) {
        if (event.kind === EventKeys.SNAPSHOT_REQUIRED.key) {
            await refreshAfterMutation(undefined, defaultWorkingRootId.value ?? undefined);
            await reloadUnmodifiedOpenFiles();
            // A snapshot covers every declared root; unloaded groups stay lazy.
            for (const rootId of Array.from(rootTrees.value.keys())) await refreshRootTree(rootId);
            return;
        }
        if (event.kind !== "file_changed" || !event.path) return;

        const affected = Array.from(openFiles.value.entries()).filter(
            ([, file]) =>
                file.path === event.path && (!event.rootId || file.rootId === event.rootId),
        );
        for (const [key, file] of affected) {
            if (file.modified) {
                openFiles.value.set(key, {
                    ...file,
                    externalChange: {
                        sequence: event.sequence,
                        changeType: event.changeType ?? "modified",
                    },
                });
            } else {
                await reloadOpenFile(event.path, file.rootId);
            }
        }
        const slash = event.path.lastIndexOf("/"),
            parentDir = slash >= 0 ? event.path.substring(0, slash) : "";
        // the event envelope's rootId is the refresh key. No positional
        // fallback; an event without rootId belongs to the default root.
        if (event.rootId && event.rootId !== defaultWorkingRootId.value) {
            expandPathDirs(parentDir);
            await refreshRootTree(event.rootId);
            return;
        }
        await refreshAfterMutation(
            parentDir,
            event.rootId ?? defaultWorkingRootId.value ?? undefined,
        );
    }

    async function loadFullContent(path: string, rootId?: string) {
        const owningRootId = rootId ?? defaultWorkingRootId.value ?? undefined;
        const key = resolveOpenFileKey(path, owningRootId);
        try {
            const res = owningRootId
                    ? await api.readFile(path, requireWorkspaceId(), owningRootId)
                    : await api.readFile(path, requireWorkspaceId()),
                file = key ? openFiles.value.get(key) : undefined;
            if (file) {
                file.content = res.content;
                file.originalContent = res.content;
                file.truncated = false;
            }
        } catch (e) {
            const { reason, code } = classifyFileOpReason(e);
            setFileOpError(
                { kind: "read", path, reason, code },
                `Failed to load full content: ${messageOf(e)}`,
            );
        }
    }

    function syncActiveFileToSession() {
        if (!sessionId.value || !activeFilePath.value) return;
        sessionStore.setFileContext(sessionId.value, {
            activeFilePath: activeFilePath.value,
            workspaceFiles: Array.from(openFiles.value.keys()),
        });
    }

    return {
        ensureWritable,
        setFileOpError,
        clearFileOpError,
        fileKey,
        resolveOpenFileKey,
        highlightFile,
        openDirectory,
        openFile,
        closeFile,
        updateFileContent,
        saveFile,
        reloadOpenFile,
        reloadUnmodifiedOpenFiles,
        applyWorkspaceEvent,
        loadFullContent,
        syncActiveFileToSession,
    };
}
