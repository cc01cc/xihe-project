import { defineStore } from "pinia";
import { ref, computed, watch } from "vue";
import { useSessionStore } from "../../../stores/session";
import { useAuthStore } from "../../../stores/auth";
import type { ApiWorkspaceRoot } from "../../../composables/api";
import type { FileNode, OpenFile, UploadItem } from "../../../types";
import type { ErrorScope, FileOpError, TreeErrorKind } from "../lib/fileOpError";
import type { OpenOutcome } from "../lib/openOutcome";
import { readActiveWorkspaceId, tabWorkspaceRevisionRef } from "../../../lib/workspaceContext";
import type { RootTreeState } from "./workspaceTreeModel";
import type {
    WorkspaceMutableState,
    WorkspaceStoreState,
    WorkspaceTreeMarks,
} from "./workspaceStoreTypes";
import { createWorkspaceFileActions } from "./workspaceFileActions";
import { createWorkspaceNodeUploadActions } from "./workspaceNodeUploadActions";
import { createWorkspaceTreeActions } from "./workspaceTreeActions";

export {
    RUNTIME_ARTIFACT_DIRS,
    VCS_INTERNAL_DIRS,
    compareTreeEntries,
    isDotfileName,
    isEmptyDirectoryNode,
    isHiddenTreeEntry,
    isRuntimeArtifact,
    isRuntimeArtifactDir,
    isVcsInternalDir,
    openFileKey,
    pruneNestedRootNodes,
    type RootTreeState,
} from "./workspaceTreeModel";

// 文件级/树级故障的判据与文案键在 `../lib/fileOpError` —— 纯函数、
// 可被组件与单测直接使用，不依赖 store 是否被测试替身（`nestedRepos.spec.ts` 等会把整个 store
// 模块换成桩，组件若仍然从 store 取新符号就会拿到 undefined）。这里 re-export 一次，
// 让 `workspace.spec.ts` 与面板用例继续从 store 取这些符号）。
export {
    classifyFileOpReason,
    classifyTreeErrorCode,
    fileOpReasonKey,
    fileOpShowsRawDetail,
    fileOpTitleKey,
    visibleErrorSlot,
    type ErrorDisplaySlot,
    type ErrorScope,
    type FileOpError,
    type FileOpKind,
    type FileOpReason,
    type TreeErrorKind,
} from "../lib/fileOpError";

export const useWorkspaceStore = defineStore("workspace", () => {
    const sessionStore = useSessionStore(),
        authStore = useAuthStore();

    const sessionId = computed<string | null>(() => sessionStore.currentSessionId),
        sessionAttachments = computed(() => sessionStore.currentSessionAttachments),
        sessionFileContext = computed(() => sessionStore.currentSessionFileContext),
        sessionAgents = computed(() => sessionStore.currentAgentIds),
        // 工作区来源与请求头同源 —— **已提交路由优先**（`lib/workspaceContext.ts`），
        // 只有没有工作区路由时才回落到 tab id / 登录态。导航目标先写 tab id 时，旧工作区页面
        // 在过渡期仍应继续用旧路由身份发请求；否则树请求会出现「头=B ∧ 路由/参数=A」。
        // **`tabWorkspaceRevisionRef()` 这行不是装饰**：`readTabWorkspaceId()` 读的是
        // `sessionStorage`，**不是响应式依赖** ⇒ 没有它，本 computed 只在 `authStore` 变化时才重算，
        // 于是「写 ctx=B」不触发重算 ⇒ 树请求仍带 A 头、切工作区不重载、两处陈旧丢弃守卫退化成空操作。
        // 计数器只做**失效信号**，值仍然逐次从 storage 读（镜像会与直接写 storage 的调用方分叉）。
        workspaceId = computed(() => {
            void tabWorkspaceRevisionRef().value;
            return readActiveWorkspaceId() ?? authStore.currentWorkspaceId;
        });

    const fileTree = ref<FileNode[]>([]),
        expandedPaths = ref<Set<string>>(new Set()),
        loading = ref(false),
        treeError = ref<string | null>(null),
        treeErrorKind = ref<TreeErrorKind>("other"),
        /**
         * **这次故障属于谁**。横幅只认 `tree`，文件级走独立的行内提示。
         * 缺省（`undefined`）时按 `tree` 渲染。
         */
        errorScope = ref<ErrorScope | null>(null),
        fileOpError = ref<FileOpError | null>(null),
        /**
         * **这次打开到底给了用户什么**。
         *
         * <p>与 `fileOpError` 是两个问题：那个回答「哪一次动作失败了」，这个回答
         * 「打开之后有东西可看吗、给了多少」。三分流（不可解析 / 太大 / 读不到）的
         * 判据集中在 `lib/openOutcome.ts` 的纯函数里，这里只存结论 —— 组件不各自写 if。
         *
         * <p>按 path 存，因为 `OpenFile` 是每文件一份；面板要显示哪个文件的元信息，
         * 就取该 path 的 outcome。切换文件不影响别的文件的结论。</p>
         */
        openOutcomes = ref<Map<string, OpenOutcome>>(new Map()),
        /**
         * 文件树快照的取数时刻（毫秒）。元信息面板靠它标「X 秒前」，
         * 把「不是我读的」与「就是这个值」区分开（假断线同族）。
         * null = 还没加载过树。
         */
        treeLoadedAt = ref<number | null>(null),
        loadedWorkspaceId = ref<string | null>(null),
        loadedRootId = ref<string | null>(null);

    /**
     * 身份代次与「被挡代次」。
     *
     * `workspaceId` 每变化一次算一代（null→id、A→B 都算）；`resumeGen` 记录 `loadTree`
     * 因身份缺失被挡住时所在的代次。重入只在「被挡的那一代正是上一代」时发生，于是：
     * ① 迟到的旧代次登记不会被用来替一个无关的新身份发请求；
     * ② 同一 tick 内连跳多次身份时 Vue 会把 watcher 合并到当代，只会发一次请求。
     * 这里刻意不用共享布尔 —— 布尔只能表达「有人被挡过」，无法表达「是谁的那一代」，
     * 也无法在旧代次作废时自我失效（同族风险：timer 句柄串台）。
     */

    // Bumped by refresh requests that arrive while a
    // load is in flight; the in-flight load re-runs itself instead of the
    // refresh being swallowed by the `loading` early-return.
    //
    // 树加载的**上下文代号**（布尔向），进入 ws-less（独立会话）上下文时关闭。
    //
    // 为什么需要它：`loadTree` 只在 `!currentWorkspaceId` 时早退，而切到 ws-less 路由时
    // `auth.workspace` 要到新视图 setup 里才清 ⇒ 中间这一拍仍有旧 id。实测（mock 车道，
    // 栈追踪里导航后 +48~81ms 仍有一条 `list_directory` 发出，栈是
    // `useWorkspaceAgentSync.handleToolResult → refreshAfterMutation → loadTree → fetchDirectoryTree`，
    // 头带的还是旧工作区。所以判据不能只看 auth ref 的更新时机，要由路由侧显式关闭这个面。
    //
    // 这四个原语都跨模块：`let` 按值传会散成多份 ⇒ 按 `chat.ts` 的
    // `recoveryGenerationState = { value: 0 }` 惯例收进一个持有对象，setup 体内只此一份。
    const mutable: WorkspaceMutableState = {
        identityGen: 0,
        resumeGen: null,
        loadTreePending: 0,
        treeContextClosed: false,
    };

    /**
     * Multi-root grouping state. `expandedRootIds` holds root groups the
     * user selected (selection gates expansion); `collapsedRootIds` records an explicit
     * collapse of the auto-expanded default group. `rootTrees` carries the lazily
     * loaded non-default root trees keyed by rootId.
     */
    const expandedRootIds = ref<Set<string>>(new Set()),
        collapsedRootIds = ref<Set<string>>(new Set()),
        rootTrees = ref<Map<string, RootTreeState>>(new Map());

    /** Declared roots in display order. `position` is display-only; `id` is identity. */
    const workspaceRoots = computed<ApiWorkspaceRoot[]>(() => {
        const roots = authStore.workspace?.roots;
        if (!roots || roots.length === 0) return [];
        return [...roots].sort((a, b) => a.position - b.position);
    });

    const isMultiRoot = computed(() => workspaceRoots.value.length > 1),
        /** The Workspace default is an explicit id. It is never `roots[0]`. */
        defaultWorkingRootId = computed(() => authStore.workspace?.defaultWorkingRootId ?? null),
        defaultRoot = computed(
            () =>
                workspaceRoots.value.find((root) => root.id === defaultWorkingRootId.value) ?? null,
        ),
        /** Blocking reasons are for the UI; CP remains the authority on Run admission. */
        rootBlockReason = computed<"no-roots" | "no-default" | "default-missing" | null>(() => {
            if (workspaceRoots.value.length === 0) return "no-roots";
            if (!defaultWorkingRootId.value) return "no-default";
            if (!defaultRoot.value) return "default-missing";
            return null;
        }),
        rootSelectionBlocked = computed(() => rootBlockReason.value !== null),
        /**
         * Owner-only disclosed host path of the default root.
         * CP already nulls `hostPath` for ordinary members; the client repeats the gate
         * so a stale or misprojected payload cannot leak a host path into a label.
         */
        defaultRootHostPath = computed(() =>
            authStore.workspace?.workspaceRole === "OWNER"
                ? (authStore.workspace?.hostPath ?? null)
                : null,
        );

    const openFiles = ref<Map<string, OpenFile>>(new Map()),
        activeFileKey = ref<string | null>(null),
        activeFileRootId = ref<string | null>(null),
        activeFilePath = ref<string | null>(null),
        /**
         * 目录的「当前定位」路径。
         *
         * <p>与 `activeFilePath` **并列而不是合并**：合并成一个 `activePath` 会让
         * `FileEditor.vue` 等处读 `activeFilePath` 的语义变模糊（它明确指「有内容的打开文件」），
         * 而目录没有内容、不参与 tab。两者互斥：开文件清目录、开目录清文件 ——
         * 否则树上会同时亮两行。</p>
         */
        activeDirPath = ref<string | null>(null),
        activeDirRootId = ref<string | null>(null);

    const showImportDialog = ref(false),
        uploadQueue = ref<UploadItem[]>([]);

    const activeFile = computed(() => {
        if (activeFileKey.value) return openFiles.value.get(activeFileKey.value) ?? null;
        // Test state may seed `activeFilePath` directly; resolve by path without
        // inventing a second root identity.
        if (!activeFilePath.value) return null;
        return (
            Array.from(openFiles.value.values()).find(
                (file) => file.path === activeFilePath.value,
            ) ?? null
        );
    });

    const openFileList = computed(() => {
        return Array.from(openFiles.value.values());
    });

    /** 动作模块与 store 之间唯一的状态交接：同一批 ref / Map，不做快照。 */
    const state: WorkspaceStoreState = {
        workspaceRoots,
        isMultiRoot,
        defaultWorkingRootId,
        defaultRoot,
        sessionId,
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
        openFiles,
        openOutcomes,
        activeFile,
        openFileList,
        activeFileKey,
        activeFileRootId,
        activeFilePath,
        activeDirPath,
        activeDirRootId,
        showImportDialog,
        uploadQueue,
    };
    const marks: WorkspaceTreeMarks = { loadedWorkspaceId, loadedRootId };
    // 每个动作工厂在 setup 体内**各构造一次**：闭包与 ref 都属当前 store 实例；
    // 禁止模块顶层 `const actions = createXxx()`（多窗口会共享同一份闭包）。
    const treeActions = createWorkspaceTreeActions({ state, marks, mutable, workspaceId });
    const fileActions = createWorkspaceFileActions({
        state,
        tree: treeActions,
        authStore,
        sessionStore,
    });
    const nodeUploadActions = createWorkspaceNodeUploadActions({
        state,
        marks,
        tree: treeActions,
        files: fileActions,
    });

    /**
     * 身份到位后自我重入一次加载。
     *
     * `workspaceId` 派生自 `authStore.currentWorkspaceId`，而 `auth.workspace` 要等
     * `GET /workspaces/{id}` 回来才有值。深链/刷新进工作区时**组件先挂载**：`FileTreePanel`
     * 的 onMounted 立刻调 loadTree，此刻 workspaceId 仍是 null ⇒ 命中上面的
     * `if (!currentWorkspaceId) return;`；而 `WorkspaceWorkbench` 的 watch 只盯路由派生的
     * `props.workspaceId`（深链首帧即为路由值，不随 hydrate 变化）⇒ 身份到位后没有任何
     * 重入点，树永久为空、0 次 `list_directory`。
     *
     * 这里放**唯一**一处「身份跃迁 ⇒ 加载」监听，同时覆盖 null→id（深链/刷新）与
     * A→B（切工作区，reset 在 Workbench 侧先跑）两种跃迁。重复调用不会多发请求：
     * loadTree 的 `loading` 排队与 `loadedWorkspaceId === currentWorkspaceId` 守卫在上方。
     */
    watch(workspaceId, (id) => {
        const previousGen = mutable.identityGen;
        mutable.identityGen += 1;
        if (!id) return;
        const resumeForThisIdentity = mutable.resumeGen === previousGen;
        mutable.resumeGen = null;
        if (resumeForThisIdentity) void treeActions.loadTree();
    });

    /**
     * Rebinding the Workspace default root invalidates the main tree only.
     * Existing Run snapshots are not represented by this tree state and are never
     * recalculated here.
     */
    watch(defaultWorkingRootId, (next, previous) => {
        if (previous === undefined || next === previous) return;
        // A workspace switch already reloads through the `workspaceId` watcher. Only
        // reload here when this workspace's projection arrived after a blocked/loaded
        // state for the same workspace.
        if (loadedWorkspaceId.value !== workspaceId.value) return;
        if (loadedRootId.value === next) return;
        loadedWorkspaceId.value = null;
        loadedRootId.value = null;
        fileTree.value = [];
        expandedPaths.value = new Set();
        collapsedRootIds.value = new Set();
        if (next) void treeActions.loadTree();
    });

    return {
        ...state,
        sessionAttachments,
        sessionFileContext,
        sessionAgents,
        rootBlockReason,
        rootSelectionBlocked,
        defaultRootHostPath,
        clearFileOpError: fileActions.clearFileOpError,
        isRootExpanded: treeActions.isRootExpanded,
        toggleRoot: treeActions.toggleRoot,
        loadRootTree: treeActions.loadRootTree,
        refreshRootTree: treeActions.refreshRootTree,
        rootTreeState: treeActions.rootTreeState,
        loadTree: treeActions.loadTree,
        refreshTree: treeActions.refreshTree,
        toggleExpand: treeActions.toggleExpand,
        highlightFile: fileActions.highlightFile,
        openDirectory: fileActions.openDirectory,
        openFile: fileActions.openFile,
        closeFile: fileActions.closeFile,
        updateFileContent: fileActions.updateFileContent,
        saveFile: fileActions.saveFile,
        reloadOpenFile: fileActions.reloadOpenFile,
        applyWorkspaceEvent: fileActions.applyWorkspaceEvent,
        deleteNode: nodeUploadActions.deleteNode,
        createFile: nodeUploadActions.createFile,
        renameNode: nodeUploadActions.renameNode,
        moveNode: nodeUploadActions.moveNode,
        duplicateNode: nodeUploadActions.duplicateNode,
        createDirectory: nodeUploadActions.createDirectory,
        refreshAfterMutation: treeActions.refreshAfterMutation,
        closeTreeContext: treeActions.closeTreeContext,
        openTreeContext: treeActions.openTreeContext,
        splitPdf: nodeUploadActions.splitPdf,
        loadFullContent: fileActions.loadFullContent,
        openImportDialog: nodeUploadActions.openImportDialog,
        closeImportDialog: nodeUploadActions.closeImportDialog,
        addToUploadQueue: nodeUploadActions.addToUploadQueue,
        removeFromUploadQueue: nodeUploadActions.removeFromUploadQueue,
        executeUpload: nodeUploadActions.executeUpload,
        syncActiveFileToSession: fileActions.syncActiveFileToSession,
        resetWorkspaceScoped: nodeUploadActions.resetWorkspaceScoped,
    };
});
