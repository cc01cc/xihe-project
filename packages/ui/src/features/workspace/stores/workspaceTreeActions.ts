import type { ComputedRef } from "vue";
import { ApiError } from "../../../composables/api";
import type { FileNode } from "../../../types";
import { humanizeErrorCode } from "../../../lib/errorMessages";
import { classifyTreeErrorCode, type TreeErrorKind } from "../lib/fileOpError";
import { fetchWorkspaceDirectoryTree } from "./workspaceDirectoryTree";
import { emptyRootTreeState, pruneNestedRootNodes, type RootTreeState } from "./workspaceTreeModel";
import type {
    WorkspaceMutableState,
    WorkspaceStoreState,
    WorkspaceTreeMarks,
} from "./workspaceStoreTypes";

/** 树级动作的依赖：`defineStore` setup 体内构造的同一批 ref / Map 与持有对象（不做快照）。 */
interface WorkspaceTreeActionsDeps {
    state: WorkspaceStoreState;
    marks: WorkspaceTreeMarks;
    mutable: WorkspaceMutableState;
    /** 工作区身份是**内部派生**（不在 store 返回面），只在树级动作里消费。 */
    workspaceId: ComputedRef<string | null>;
}

/** 树级动作的对外形状：文件动作与节点动作按需取用其中函数。 */
export type WorkspaceTreeActions = ReturnType<typeof createWorkspaceTreeActions>;

/**
 * 树级动作：身份校验、树加载/刷新、根分组、树级错误通道与变更后的刷新。
 *
 * <p>互递归的 `setTreeError ↔ loadTree ↔ refreshAfterMutation` 全在本模块 —— 跨模块不许靠
 * 回调注入或事件总线绕；本模块只依赖 state 与 `mutable` 持有对象。</p>
 */
export function createWorkspaceTreeActions(deps: WorkspaceTreeActionsDeps) {
    const mutable = deps.mutable;
    const { workspaceId } = deps;
    const { loadedWorkspaceId, loadedRootId } = deps.marks;
    const {
        workspaceRoots,
        isMultiRoot,
        defaultWorkingRootId,
        defaultRoot,
        fileTree,
        expandedPaths,
        loading,
        treeError,
        treeErrorKind,
        errorScope,
        fileOpError,
        treeLoadedAt,
        expandedRootIds,
        collapsedRootIds,
        rootTrees,
    } = deps.state;

    function requireWorkspaceId(): string {
        if (!workspaceId.value) {
            throw new ApiError({
                status: 400,
                code: "WORKSPACE_CONTEXT_REQUIRED",
                detail: "Workspace context is required",
                requestId: "client",
            });
        }
        return workspaceId.value;
    }

    /**
     * Single writer for `treeError` so the visible category can never drift from the
     * message. Defaults to `other`, which renders the generic copy
     * plus the detail line; load failures pass the classified kind.
     */
    function setTreeError(message: string | null, kind: TreeErrorKind = "other") {
        treeError.value = message;
        treeErrorKind.value = message ? kind : "other";
        // `message === null` 是「树级通道变干净」，不是「所有通道都干净」：文件级提示可能
        // 正挂在屏幕上（`loadTree()` 一进来就会清树级通道）。这里若把 scope 一并置 null，
        // 一次后台刷新就会让文件级提示位凭空消失（`visibleErrorSlot` 会判成 none）。
        if (message) errorScope.value = "tree";
        else if (errorScope.value === "tree") errorScope.value = null;
        // 树级故障优先：真·树拉不起来时让文件级提示位让路（一屏只留一条红）。
        // **只在树级故障出现时**收文件级提示，不在「树重新加载成功」时收 ——
        // `loadTree()` 开头就调 `setTreeError(null)`，若这里无条件清空，一次后台刷新
        // （文件事件）就会把用户还没看完的「这个文件打不开」悄悄抹掉。文件级提示的清除
        // 出口只有三个：用户关掉、下一次打开成功、工作区切换。
        if (message) fileOpError.value = null;
    }

    /** 路由宣布「进入 ws-less 上下文」时调用：关面 + 清排队 + 让已加载标记失效。 */
    function closeTreeContext() {
        mutable.treeContextClosed = true;
        mutable.loadTreePending = 0;
        loadedWorkspaceId.value = null;
        loadedRootId.value = null;
    }

    /** 回到工作区上下文时调用：重新开面（不会自动加载，仍由既有触发点发起）。 */
    function openTreeContext() {
        mutable.treeContextClosed = false;
    }

    /** `rootId` scopes the recursive listing to one declared root. */
    async function fetchDirectoryTree(dirPath: string, rootId?: string): Promise<FileNode[]> {
        return fetchWorkspaceDirectoryTree({
            dirPath,
            rootId,
            workspaceId: requireWorkspaceId(),
            isClosed: () => mutable.treeContextClosed,
        });
    }

    async function loadTree() {
        const currentWorkspaceId = workspaceId.value,
            currentRootId = defaultWorkingRootId.value;
        if (!currentWorkspaceId) {
            // 深链/刷新时组件先挂载、auth.workspace 尚未 hydrate ⇒ 这一次必然被挡。
            // 记下被挡的代次，等身份到位（见下方 watch）再重入，否则树会永久为空
            // （实测：被挡时 0 次 list_directory。）
            mutable.resumeGen = mutable.identityGen;
            return;
        }
        // A workspace switch can arrive while the previous load is in
        // flight. Queue it instead of dropping it, otherwise the new workspace keeps
        // an empty tree and nothing retries it.
        if (loading.value) {
            if (
                loadedWorkspaceId.value !== currentWorkspaceId ||
                loadedRootId.value !== currentRootId
            ) {
                mutable.loadTreePending += 1;
            }
            return;
        }
        if (loadedWorkspaceId.value === currentWorkspaceId && loadedRootId.value === currentRootId)
            return;
        // ws-less 上下文里不发树请求（旧 id 会被显式带进 POST /mcp）。
        if (mutable.treeContextClosed) return;
        // No explicit default root, or a default that no longer names a
        // declared root, means no tree and no selection. This is a blocked state,
        // never a "pick the first root" state.
        if (!currentRootId || !defaultRoot.value) {
            loadedWorkspaceId.value = currentWorkspaceId;
            loadedRootId.value = null;
            fileTree.value = [];
            setTreeError(null);
            return;
        }

        loading.value = true;
        setTreeError(null);
        try {
            // E2E seeding hook (mock profile only): lets Playwright inject a tree
            // without a live CP+MCP chain. Never set by production code.
            if (typeof localStorage !== "undefined") {
                try {
                    const seed = localStorage.getItem("xihe-mock-filetree");
                    if (seed) {
                        fileTree.value = JSON.parse(seed) as FileNode[];
                        treeLoadedAt.value = Date.now();
                        loadedWorkspaceId.value = currentWorkspaceId;
                        return;
                    }
                } catch {
                    // fall through to the real chain
                }
            }
            const nodes = pruneNestedRootNodes(
                await fetchDirectoryTree("", currentRootId),
                currentRootId,
                workspaceRoots.value,
            );
            if (mutable.treeContextClosed) return;
            // The workspace may have changed while awaiting; a stale
            // result must be dropped instead of painting workspace A's tree under B.
            if (workspaceId.value !== currentWorkspaceId) return;
            fileTree.value = nodes;
            treeLoadedAt.value = Date.now();
            loadedWorkspaceId.value = currentWorkspaceId;
            loadedRootId.value = currentRootId;
        } catch (e) {
            // 路由已离开文件树上下文：这次请求的失败属于已卸载的树，不得把不可见的
            // 503 写回全局 store，更不能在任务/概览页伪装成页面级故障。
            if (mutable.treeContextClosed) return;
            // Route load failures through the stable-code mapping so a
            // dependency outage is not rendered as the raw upstream detail, and keep the
            // category so the panel can show cause-specific visible copy.
            setTreeError(
                humanizeFileError(e, "加载文件树失败"),
                classifyTreeErrorCode(e instanceof ApiError ? e.problem.code : null),
            );
        } finally {
            // Refresh requests that arrive while a load is
            // in flight are counted by refreshAfterMutation; drain them here instead
            // of letting the `loading` early-return swallow the refresh permanently.
            loading.value = false;
            while (mutable.loadTreePending > 0) {
                mutable.loadTreePending -= 1;
                if (mutable.treeContextClosed) break;
                const targetId: string = workspaceId.value;
                if (!targetId) break;
                // 排队者若**目标层已经加载完**就不该整轮重跑。
                // 修前这里只判 targetId ⇒ 首载期间来第二次调用（面板 onMounted 与 Workbench 的
                // workspaceId watch 是两个触发点）时，第二轮必然把同一份树再拉一遍：实测
                // list_directory 14 次 = 7 path × 2 轮，首行 5.9–6.1 s（真栈读数的典型量级）。
                // 跳过条件只认「已加载的同 id」—— 切工作区时 loadedWorkspaceId 不同，照常重拉。
                if (loadedWorkspaceId.value === targetId) continue;
                loading.value = true;
                try {
                    const nodes = pruneNestedRootNodes(
                        await fetchDirectoryTree("", currentRootId),
                        currentRootId,
                        workspaceRoots.value,
                    );
                    if (mutable.treeContextClosed) continue;
                    if (workspaceId.value !== targetId) continue;
                    fileTree.value = nodes;
                    treeLoadedAt.value = Date.now();
                    loadedWorkspaceId.value = targetId;
                    loadedRootId.value = currentRootId;
                } catch (e) {
                    if (mutable.treeContextClosed) continue;
                    setTreeError(
                        humanizeFileError(e, "加载文件树失败"),
                        classifyTreeErrorCode(e instanceof ApiError ? e.problem.code : null),
                    );
                } finally {
                    loading.value = false;
                }
            }
        }
    }

    async function refreshTree() {
        expandedPaths.value = new Set();
        loadedWorkspaceId.value = null;
        loadedRootId.value = null;
        await loadTree();
        // The panel-head refresh covers every loaded root group; unloaded groups stay lazy.
        for (const rootId of Array.from(rootTrees.value.keys())) await refreshRootTree(rootId);
    }

    function toggleExpand(path: string) {
        const next = new Set(expandedPaths.value);
        if (next.has(path)) next.delete(path);
        else next.add(path);
        expandedPaths.value = next;
    }

    // ------------------------------------------------------------------
    // per-root grouping (design §5 candidate ①)
    // ------------------------------------------------------------------

    /** The Workspace default root group auto-expands; an explicit user collapse wins. */
    function isRootExpanded(rootId: string): boolean {
        if (collapsedRootIds.value.has(rootId)) return false;
        if (expandedRootIds.value.has(rootId)) return true;
        return isMultiRoot.value && rootId === defaultWorkingRootId.value;
    }

    /** Selection gates expansion: selecting a root group loads its tree on first use. */
    function toggleRoot(rootId: string) {
        const expanded = isRootExpanded(rootId);
        const nextExpanded = new Set(expandedRootIds.value),
            nextCollapsed = new Set(collapsedRootIds.value);
        if (expanded) {
            nextExpanded.delete(rootId);
            nextCollapsed.add(rootId);
        } else {
            nextExpanded.add(rootId);
            nextCollapsed.delete(rootId);
        }
        expandedRootIds.value = nextExpanded;
        collapsedRootIds.value = nextCollapsed;
        if (!expanded) {
            if (rootId === defaultWorkingRootId.value) {
                if (loadedWorkspaceId.value !== workspaceId.value || loadedRootId.value !== rootId)
                    void loadTree();
            } else {
                const state = rootTrees.value.get(rootId);
                if (!state || (!state.loaded && !state.loading)) void loadRootTree(rootId);
            }
        }
    }

    /**
     * Load (or reload) one root group's tree. The Workspace default root reuses
     * `loadTree`; every other root is listed root-scoped and cached in `rootTrees`.
     */
    async function loadRootTree(rootId: string) {
        if (rootId === defaultWorkingRootId.value) {
            await loadTree();
            return;
        }
        const current = rootTrees.value.get(rootId) ?? emptyRootTreeState();
        if (current.loading) return;
        const pending: RootTreeState = { ...current, loading: true, error: null };
        rootTrees.value = new Map(rootTrees.value).set(rootId, pending);
        try {
            // E2E seeding hook (mock profile only): per-root trees without a live
            // CP+MCP chain. Never set by production code.
            if (typeof localStorage !== "undefined") {
                try {
                    const seed = localStorage.getItem("xihe-mock-filetree-roots");
                    if (seed) {
                        const parsed = JSON.parse(seed) as Record<string, FileNode[]>;
                        if (Array.isArray(parsed?.[rootId])) {
                            rootTrees.value = new Map(rootTrees.value).set(rootId, {
                                nodes: parsed[rootId],
                                loaded: true,
                                loading: false,
                                error: null,
                            });
                            return;
                        }
                    }
                } catch {
                    // fall through to the real chain
                }
            }
            const currentWorkspaceId = workspaceId.value;
            const nodes = await fetchDirectoryTree("", rootId);
            // Same stale-workspace rule as loadTree: a result fetched for workspace A
            // must never paint under workspace B's root groups.
            if (workspaceId.value !== currentWorkspaceId) return;
            rootTrees.value = new Map(rootTrees.value).set(rootId, {
                nodes,
                loaded: true,
                loading: false,
                error: null,
            });
        } catch (e) {
            rootTrees.value = new Map(rootTrees.value).set(rootId, {
                ...pending,
                loading: false,
                error: humanizeFileError(e, "加载根文件列表失败"),
            });
        }
    }

    /** Re-list a secondary root in place (event refresh keeps group expansion). */
    async function refreshRootTree(rootId: string) {
        if (rootId === defaultWorkingRootId.value) {
            loadedRootId.value = null;
            await loadTree();
            return;
        }
        const current = rootTrees.value.get(rootId);
        if (!current || !current.loaded) return;
        await loadRootTree(rootId);
    }

    function rootTreeState(rootId: string): RootTreeState {
        return rootTrees.value.get(rootId) ?? emptyRootTreeState();
    }

    function findFileSize(path: string, rootId?: string | null): number | undefined {
        function walk(nodes: FileNode[]): number | undefined {
            for (const n of nodes) {
                if (n.path === path) return n.size;
                if (n.children) {
                    const found = walk(n.children);
                    if (found !== undefined) return found;
                }
            }
            return undefined;
        }
        if (!rootId || rootId === defaultWorkingRootId.value) return walk(fileTree.value);
        return walk(rootTrees.value.get(rootId)?.nodes ?? []);
    }

    /** 安全取消息（`e` 可能是任意 throw 值）。 */
    function messageOf(e: unknown): string {
        return e instanceof Error ? e.message : String(e);
    }

    function humanizeFileError(e: unknown, fallback: string): string {
        if (e instanceof ApiError) {
            const code = e.problem.code,
                mapped = humanizeErrorCode(code, e.problem.detail);
            if (mapped && mapped !== `${code}: ${e.problem.detail}`) return mapped;
            if (e.problem.detail) return `${fallback}: ${e.problem.detail}`;
        }
        return `${fallback}: ${e instanceof Error ? e.message : String(e)}`;
    }

    /**
     * 把 `path` 的祖先链逐级加入展开集合（O(路径深度)，不需要任何索引或后端支持）。
     *
     * <p><b>本函数是这个能力的**唯一**实现。</b>展开祖先链只保留这一处：
     * 另一份同形逻辑只差「含不含自身最后一段」，两处并存必然漂。
     * 因此用带 `includeSelf` 的实现同时覆盖两种调用。</p>
     *
     * <p><b>幂等</b>：只往 Set 里**加**，不重置、不删 —— 重复调用结果不变，也不覆盖用户已经
     * 手动展开的其它分支（这是与 `refreshTree` 那种「清空重建」的关键区别）。</p>
     *
     * @param includeSelf 目录定位 = true（展开到目录本身，不含其子项）；
     *   为变更刷新准备父目录 = false（最后一段是父目录，本身要展开）。
     */
    function expandPathChain(path: string, includeSelf: boolean) {
        if (!path) return;
        const next = new Set(expandedPaths.value),
            parts = path.split("/").filter(Boolean),
            limit = includeSelf ? parts.length : parts.length - 1;
        let current = "";
        for (let i = 0; i < limit; i += 1) {
            current = current ? `${current}/${parts[i]}` : parts[i];
            next.add(current);
        }
        if (next.size !== expandedPaths.value.size) expandedPaths.value = next;
    }

    /** 兼容壳：`refreshAfterMutation` 等既有调用点按「展开 dir 及其祖先」语义使用。 */
    function expandPathDirs(dir: string) {
        expandPathChain(dir, true);
    }

    /**
     * Reload the owning root's tree while keeping the current expansion state.
     * `rootId` defaults to the Workspace default root; a non-default root refreshes
     * only its own lazy group.
     */
    async function refreshAfterMutation(keepExpandedDir?: string, rootId?: string) {
        // 上下文已关闭（ws-less）时不得借口「mutation 落地」再发一轮树请求。
        if (mutable.treeContextClosed) return;
        expandPathDirs(keepExpandedDir ?? "");
        if (rootId && rootId !== defaultWorkingRootId.value) {
            await loadRootTree(rootId);
            return;
        }
        // If a load is already running, its result is
        // stale by definition (the mutation just landed). Register a pending
        // reload so the in-flight loadTree re-runs instead of the refresh being
        // swallowed by the `loading` early-return.
        if (loading.value) {
            mutable.loadTreePending += 1;
            loadedWorkspaceId.value = null;
            return;
        }
        loadedWorkspaceId.value = null;
        await loadTree();
    }

    return {
        requireWorkspaceId,
        setTreeError,
        closeTreeContext,
        openTreeContext,
        fetchDirectoryTree,
        loadTree,
        refreshTree,
        toggleExpand,
        isRootExpanded,
        toggleRoot,
        loadRootTree,
        refreshRootTree,
        rootTreeState,
        findFileSize,
        messageOf,
        humanizeFileError,
        expandPathChain,
        expandPathDirs,
        refreshAfterMutation,
    };
}
