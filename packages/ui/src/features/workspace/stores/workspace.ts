import { defineStore } from "pinia";
import { ref, computed, watch } from "vue";
import { useSessionStore } from "../../../stores/session";
import { useAuthStore } from "../../../stores/auth";
import { api, apiPost, ApiError } from "../../../composables/api";
import type { ApiWorkspaceRoot } from "../../../composables/api";
import { readFilePreview } from "../composables/fileService";
import { classifyOpenOutcome, isOpenFailure, type OpenOutcome } from "../lib/openOutcome";
import {
    classifyFileOpReason,
    classifyTreeErrorCode,
    type ErrorScope,
    type FileOpError,
    type TreeErrorKind,
} from "../lib/fileOpError";
import { readActiveWorkspaceId, tabWorkspaceRevisionRef } from "../../../lib/workspaceContext";
import { humanizeErrorCode } from "../../../lib/errorMessages";
import { logger } from "../../../lib/logger";
import type { FileNode, OpenFile, UploadItem, WorkspaceEvent } from "../../../types";

function detectLanguage(path: string): string {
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

/**
 * 运行产物【文件】：不进树（.xihe-* 运行时状态、容器运行时日志）。
 * task-484：语义未变，只是从私有提升为导出 —— 原先 stores/workspace.ts 与 FileTree.vue
 * 各写一份同样的正则，改一处会漂。
 */
export function isRuntimeArtifact(name: string): boolean {
    return name.startsWith(".xihe-") || /^container-runtime\.log(?:\..*)?$/.test(name);
}

/**
 * 运行产物【目录】：不进树。
 * Lead 2026-11-14 裁定（task-484 / D-1393）：空 `logs` 目录维持隐藏是**合法例外**，
 * 不算 D-1234「空目录都显示」的缺口 —— 它与 .xihe-* 同属运行产物目录。
 * 单立常量的理由：原实现把 `name === "logs"` 直接写在两处（store 与 FileTree），
 * 而「空则隐、非空则显」这种半条规则散落两处必然不自洽；此处收成一处判据。
 * 【不要】把这里扩成「隐藏所有 logs」—— 那会改变用户可见面，属另一个决策。
 */
export const RUNTIME_ARTIFACT_DIRS: readonly string[] = ["logs"];

export function isRuntimeArtifactDir(name: string): boolean {
    return RUNTIME_ARTIFACT_DIRS.includes(name);
}

/**
 * VCS 内部目录：不进树（**.git 目录**）。
 * D-1234 边界（台账 lead-decisions-ledger.md:9451-9452）：显示 dotfile ≠ 显示 .git ——
 * 「不暴露版本库内部」与「不隐藏所有 dotfile」独立成立。
 * 【关键区分】只有**目录**形态的 .git 被排除：worktree 子仓的 .git 是**文件**（gitdir 指针），
 * 它必须保留可见可读（task-378 T3：\`.git\` 以文件呈现可读 gitdir，当目录展开/报错才红）。
 */
export const VCS_INTERNAL_DIRS: readonly string[] = [".git"];

export function isVcsInternalDir(name: string, isDir: boolean): boolean {
    return isDir && VCS_INTERNAL_DIRS.includes(name);
}

/** dotfile（以 `.` 开头的条目）。D-1234：可见、排普通条目之后、置灰。 */
export function isDotfileName(name: string): boolean {
    return name.startsWith(".");
}

/**
 * 空目录判据（D-1234「空目录淡样式」的唯一来源）。
 * 卡面明确要求「在 store 层露出判据，不许在模板里靠猜」⇒ 模板只消费这个函数。
 */
export function isEmptyDirectoryNode(node: Pick<FileNode, "type" | "children">): boolean {
    return node.type === "directory" && (node.children?.length ?? 0) === 0;
}

/** 树里是否隐藏该条目（唯一判据；store 构建与 FileTree 渲染共用）。 */
export function isHiddenTreeEntry(entry: { name: string; type: "file" | "directory" }): boolean {
    return (
        isRuntimeArtifact(entry.name) || isVcsInternalDir(entry.name, entry.type === "directory")
    );
}

/**
 * 同层排序（D-1234）：普通条目在前、dotfile 在后，各组内按名称升序。
 * 目录组与文件组各自排序、目录组整体在前 —— 这部分沿用既有行为，未改。
 */
export function compareTreeEntries(left: { name: string }, right: { name: string }): number {
    const leftDotfile = isDotfileName(left.name),
        rightDotfile = isDotfileName(right.name);
    if (leftDotfile !== rightDotfile) return leftDotfile ? 1 : -1;
    return left.name.localeCompare(right.name);
}

// task-59（D-1708 缺陷 B）：文件级/树级故障的判据与文案键在 `../lib/fileOpError` —— 纯函数、
// 可被组件与单测直接使用，不依赖 store 是否被测试替身（`nestedRepos.spec.ts` 等会把整个 store
// 模块换成桩，组件若仍然从 store 取新符号就会拿到 undefined）。这里 re-export 一次，
// 保持既有导入路径（`workspace.spec.ts` 与面板用例都从 store 取这些符号）。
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

/**
 * task-2091: per-root lazy tree state. The Workspace default root keeps living in
 * `fileTree`; every other declared root is loaded on selection only.
 */
export interface RootTreeState {
    nodes: FileNode[];
    loaded: boolean;
    loading: boolean;
    error: string | null;
}

function emptyRootTreeState(): RootTreeState {
    return { nodes: [], loaded: false, loading: false, error: null };
}

/** task-2091: relative paths are only unique inside one declared root. */
export function openFileKey(
    rootId: string | null | undefined,
    path: string,
    defaultRootId?: string | null,
): string {
    if (!rootId || rootId === defaultRootId) return path;
    return `${rootId}\u0000${path}`;
}

/**
 * task-2091: when the parent is the Workspace default root, the wire path of any
 * nested declared root is workspace-relative, so that subtree must not be mounted a
 * second time under the parent group. Other parents do not expose a derivable
 * relative path; they are left untouched rather than guessed.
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

export const useWorkspaceStore = defineStore("workspace", () => {
    const sessionStore = useSessionStore(),
        authStore = useAuthStore();

    const sessionId = computed<string | null>(() => sessionStore.currentSessionId),
        sessionAttachments = computed(() => sessionStore.currentSessionAttachments),
        sessionFileContext = computed(() => sessionStore.currentSessionFileContext),
        sessionAgents = computed(() => sessionStore.currentAgentIds),
        // task-188：工作区来源与请求头同源 —— **已提交路由优先**（`lib/workspaceContext.ts`），
        // 只有没有工作区路由时才回落到 tab id / 登录态。导航目标先写 tab id 时，旧工作区页面
        // 在过渡期仍应继续用旧路由身份发请求；否则树请求会出现「头=B ∧ 路由/参数=A」。
        //
        // **`tabWorkspaceRevisionRef()` 这行不是装饰**（`D-1565`）：`readTabWorkspaceId()` 读的是
        // `sessionStorage`，**不是响应式依赖** ⇒ 没有它，本 computed 只在 `authStore` 变化时才重算，
        // 于是「写 ctx=B」不触发重算 ⇒ 树请求仍带 A 头、切工作区不重载、两处陈旧丢弃守卫退化成空操作。
        // 计数器只做**失效信号**，值仍然逐次从 storage 读（镜像会与直接写 storage 的调用方分叉）。
        workspaceId = computed(() => {
            void tabWorkspaceRevisionRef().value;
            return readActiveWorkspaceId() ?? authStore.currentWorkspaceId;
        });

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

    /** PLAN-0559: VIEWER is read-only; CP remains authoritative. */
    function ensureWritable(): boolean {
        if (authStore.canWriteWorkspace) return true;
        // task-59：只读拒绝是**文件级**语义（没有对象、也不是「树加载」）⇒ 走文件通道，
        // 面板不再把「这个工作区不能改」渲染成「文件树加载失败」。
        setFileOpError(
            { kind: "readonly", path: null, reason: "other", code: null },
            "当前工作区为只读（VIEWER），无法修改内容",
        );
        return false;
    }

    const fileTree = ref<FileNode[]>([]),
        expandedPaths = ref<Set<string>>(new Set()),
        loading = ref(false),
        treeError = ref<string | null>(null),
        treeErrorKind = ref<TreeErrorKind>("other"),
        /**
         * task-59：**这次故障属于谁**。横幅只认 `tree`，文件级走独立的行内提示。
         * 兼容口径：旧夹具没有这个字段（undefined）⇒ 照 `tree` 渲染，与修前一致。
         */
        errorScope = ref<ErrorScope | null>(null),
        fileOpError = ref<FileOpError | null>(null),
        /**
         * task-78（Q-1116-21）：**这次打开到底给了用户什么**。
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
         * 把「不是我读的」与「就是这个值」区分开（P1-1 假断线同族）。
         * null = 还没加载过树。
         */
        treeLoadedAt = ref<number | null>(null),
        loadedWorkspaceId = ref<string | null>(null),
        loadedRootId = ref<string | null>(null);

    /**
     * task-498：身份代次与「被挡代次」。
     *
     * `workspaceId` 每变化一次算一代（null→id、A→B 都算）；`resumeGen` 记录 `loadTree`
     * 因身份缺失被挡住时所在的代次。重入只在「被挡的那一代正是上一代」时发生，于是：
     * ① 迟到的旧代次登记不会被用来替一个无关的新身份发请求；
     * ② 同一 tick 内连跳多次身份时 Vue 会把 watcher 合并到当代，只会发一次请求。
     * 这里刻意不用共享布尔 —— 布尔只能表达「有人被挡过」，无法表达「是谁的那一代」，
     * 也无法在旧代次作废时自我失效（同族教训见 task-497 的 timer 句柄串台）。
     */
    let identityGen = 0,
        resumeGen: number | null = null;

    /**
     * task-2091: multi-root grouping state. `expandedRootIds` holds root groups the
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
         * Owner-only disclosed host path of the default root (legacy label fallback).
         * CP already nulls `hostPath` for ordinary members; the client repeats the gate
         * so a stale or misprojected payload cannot leak a host path into a label.
         */
        defaultRootHostPath = computed(() =>
            authStore.workspace?.workspaceRole === "OWNER"
                ? (authStore.workspace?.hostPath ?? null)
                : null,
        );

    /** Default-root files keep the bare path; every other root is namespaced by rootId. */
    function fileKey(rootId: string | null | undefined, path: string): string {
        return openFileKey(rootId, path, defaultWorkingRootId.value);
    }

    /**
     * Single writer for `treeError` so the visible category can never drift from the
     * message (PLAN-0557/BL-109). Defaults to `other`, which renders the generic copy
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

    /**
     * 文件级故障的唯一写入口（task-59）。**仍然写 `treeError`** —— 那是 `FileNodeMenu`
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
    // PLAN-0365 (root cause C): bumped by refresh requests that arrive while a
    // load is in flight; the in-flight load re-runs itself instead of the
    // refresh being swallowed by the `loading` early-return.
    let loadTreePending = 0;

    /**
     * task-602：树加载的**上下文代号**（布尔向），进入 ws-less（独立会话）上下文时关闭。
     *
     * <p>为什么需要它：`loadTree` 只在 `!currentWorkspaceId` 时早退，而切到 ws-less 路由时
     * `auth.workspace` 要到新视图 setup 里才清 ⇒ 中间这一拍仍有旧 id。实测（mock 车道，
     * `task602-stacks.json`）导航后 +48~81ms 仍有一条 `list_directory` 发出，栈是
     * `useWorkspaceAgentSync.handleToolResult → refreshAfterMutation → loadTree → fetchDirectoryTree`，
     * 头带的还是旧工作区。所以判据不能只看 auth ref 的更新时机，要由路由侧显式关闭这个面。</p>
     */
    let treeContextClosed = false;

    /** 路由宣布「进入 ws-less 上下文」时调用：关面 + 清排队 + 让已加载标记失效。 */
    function closeTreeContext() {
        treeContextClosed = true;
        loadTreePending = 0;
        loadedWorkspaceId.value = null;
        loadedRootId.value = null;
    }

    /** 回到工作区上下文时调用：重新开面（不会自动加载，仍由既有触发点发起）。 */
    function openTreeContext() {
        treeContextClosed = false;
    }

    const openFiles = ref<Map<string, OpenFile>>(new Map()),
        activeFileKey = ref<string | null>(null),
        activeFileRootId = ref<string | null>(null),
        activeFilePath = ref<string | null>(null),
        /**
         * task-76：目录的「当前定位」路径。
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
        // Legacy/test state may seed `activeFilePath` directly; resolve by path without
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

    /**
     * task-2091: `rootId` scopes the recursive listing to one declared root. Paths stay
     * root-relative; the Runtime resolves the root, never the UI.
     */
    async function fetchDirectoryTree(dirPath: string, rootId?: string): Promise<FileNode[]> {
        if (treeContextClosed) return [];
        const nodes: FileNode[] = [];
        const res = await api.listDirectory(dirPath, requireWorkspaceId(), rootId);
        if (treeContextClosed) return [];
        // task-484：过滤与排序都走上面导出的统一判据（此前过滤只挡运行产物文件、
        // .git 目录会一路进树；排序用纯 localeCompare 让 dotfile 排到最前，与 D-1234 相反）。
        const entries = (res?.entries ?? []).filter((entry: any) => !isHiddenTreeEntry(entry));
        const dirs = entries.filter((e: any) => e.type === "directory").sort(compareTreeEntries),
            files = entries.filter((e: any) => e.type === "file").sort(compareTreeEntries);
        for (const dir of dirs) {
            if (treeContextClosed) return [];
            const childPath = dirPath ? `${dirPath}/${dir.name}` : dir.name,
                children = await fetchDirectoryTree(childPath, rootId);
            if (treeContextClosed) return [];
            // 运行产物目录：空则隐（Lead 2026-11-14 裁定的合法例外），非空则显。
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

    // PLAN-292 T6: raster-image extensions routed to the binary-safe
    // read_file_range path (aligned with FileEditor's isImage list);
    // svg is text and takes the utf8 data-URL branch below.
    const IMAGE_PREVIEW_EXTENSIONS = new Set(["png", "jpg", "jpeg", "gif", "webp"]);

    function detectMimeType(name: string): string {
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

    async function loadTree() {
        const currentWorkspaceId = workspaceId.value,
            currentRootId = defaultWorkingRootId.value;
        if (!currentWorkspaceId) {
            // task-498：深链/刷新时组件先挂载、auth.workspace 尚未 hydrate ⇒ 这一次必然被挡。
            // 记下被挡的代次，等身份到位（见下方 watch）再重入，否则树会永久为空
            // （实测：修前 0 次 list_directory，见 task-498 证据包）。
            resumeGen = identityGen;
            return;
        }
        // S3a audit P1-2: a workspace switch can arrive while the previous load is in
        // flight. Queue it instead of dropping it, otherwise the new workspace keeps
        // an empty tree and nothing retries it.
        if (loading.value) {
            if (
                loadedWorkspaceId.value !== currentWorkspaceId ||
                loadedRootId.value !== currentRootId
            ) {
                loadTreePending += 1;
            }
            return;
        }
        if (loadedWorkspaceId.value === currentWorkspaceId && loadedRootId.value === currentRootId)
            return;
        // task-602：ws-less 上下文里不发树请求（旧 id 会被显式带进 POST /mcp）。
        if (treeContextClosed) return;
        // task-2091: no explicit default root, or a default that no longer names a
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
            if (treeContextClosed) return;
            // S3a audit P1-2: the workspace may have changed while awaiting; a stale
            // result must be dropped instead of painting workspace A's tree under B.
            if (workspaceId.value !== currentWorkspaceId) return;
            fileTree.value = nodes;
            treeLoadedAt.value = Date.now();
            loadedWorkspaceId.value = currentWorkspaceId;
            loadedRootId.value = currentRootId;
        } catch (e) {
            // 路由已离开文件树上下文：这次请求的失败属于已卸载的树，不得把不可见的
            // 503 写回全局 store，更不能在任务/概览页伪装成页面级故障。
            if (treeContextClosed) return;
            // PLAN-0557/BL-109: route load failures through the stable-code mapping so a
            // dependency outage is not rendered as the raw upstream detail, and keep the
            // category so the panel can show cause-specific visible copy.
            setTreeError(
                humanizeFileError(e, "加载文件树失败"),
                classifyTreeErrorCode(e instanceof ApiError ? e.problem.code : null),
            );
        } finally {
            // PLAN-0365 (root cause C): refresh requests that arrive while a load is
            // in flight are counted by refreshAfterMutation; drain them here instead
            // of letting the `loading` early-return swallow the refresh permanently.
            loading.value = false;
            while (loadTreePending > 0) {
                loadTreePending -= 1;
                if (treeContextClosed) break;
                const targetId: string = workspaceId.value;
                if (!targetId) break;
                // task-532：排队者若**目标层已经加载完**就不该整轮重跑。
                //
                // 修前这里只判 targetId ⇒ 首载期间来第二次调用（面板 onMounted 与 Workbench 的
                // workspaceId watch 是两个触发点）时，第二轮必然把同一份树再拉一遍：实测
                // list_directory 14 次 = 7 path × 2 轮，首行 5.9–6.1 s（task-531 证据包）。
                // 跳过条件只认「已加载的同 id」—— 切工作区时 loadedWorkspaceId 不同，照常重拉。
                if (loadedWorkspaceId.value === targetId) continue;
                loading.value = true;
                try {
                    const nodes = pruneNestedRootNodes(
                        await fetchDirectoryTree("", currentRootId),
                        currentRootId,
                        workspaceRoots.value,
                    );
                    if (treeContextClosed) continue;
                    if (workspaceId.value !== targetId) continue;
                    fileTree.value = nodes;
                    treeLoadedAt.value = Date.now();
                    loadedWorkspaceId.value = targetId;
                    loadedRootId.value = currentRootId;
                } catch (e) {
                    if (treeContextClosed) continue;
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

    /**
     * task-498：身份到位后自我重入一次加载。
     *
     * `workspaceId` 派生自 `authStore.currentWorkspaceId`，而 `auth.workspace` 要等
     * `GET /workspaces/{id}` 回来才有值。深链/刷新进工作区时**组件先挂载**：`FileTreePanel`
     * 的 onMounted 立刻调 loadTree，此刻 workspaceId 仍是 null ⇒ 命中上面的
     * `if (!currentWorkspaceId) return;`；而 `WorkspaceWorkbench` 的 watch 只盯路由派生的
     * `props.workspaceId`（深链首帧即为路由值，不随 hydrate 变化）⇒ 身份到位后没有任何
     * 重入点，树永久为空、0 次 `list_directory`（实测见 task-498 证据包）。
     *
     * 这里放**唯一**一处「身份跃迁 ⇒ 加载」监听，同时覆盖 null→id（深链/刷新）与
     * A→B（切工作区，reset 在 Workbench 侧先跑）两种跃迁。重复调用不会多发请求：
     * loadTree 的 `loading` 排队与 `loadedWorkspaceId === currentWorkspaceId` 守卫在上方。
     */
    watch(workspaceId, (id) => {
        const previousGen = identityGen;
        identityGen += 1;
        if (!id) return;
        const resumeForThisIdentity = resumeGen === previousGen;
        resumeGen = null;
        if (resumeForThisIdentity) void loadTree();
    });

    /**
     * task-2091: rebinding the Workspace default root invalidates the main tree only.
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
        if (next) void loadTree();
    });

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
    // PLAN-0639 M2: per-root grouping (design §5 candidate ①)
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

    function resolveOpenFileKey(path: string, rootId?: string | null): string | null {
        if (rootId) return fileKey(rootId, path);
        if (activeFilePath.value === path && activeFileKey.value) return activeFileKey.value;
        const match = Array.from(openFiles.value.values()).find((file) => file.path === path);
        return match ? fileKey(match.rootId, match.path) : null;
    }

    /**
     * task-2091: `rootId` is the stable scope. Omitted uses the Workspace default
     * root, never a positional root or a path-derived guess.
     */
    async function openFile(path: string, rootId?: string) {
        // task-76：**用户手动开文件必须定位到树里**。
        // 此前只有 Agent 读文件（`useWorkspaceAgentSync.ts:30`）会调 `highlightFile`，
        // 用户点树 / 点 tab 走的是本函数、从不展开祖先 ⇒ 打开深层文件时看不到自己在树里的位置。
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
        // task-78：打开尝试开始 ⇒ 该 path 上一条结论也陈旧了（旧结论会带着「读不到」标到
        // 新一次尝试上，用户会看到「没权限」而其实这次读到了）。
        openOutcomes.value.delete(key);
        const preview = (size: number | undefined) =>
            owningRootId
                ? readFilePreview(path, size, requireWorkspaceId(), owningRootId)
                : readFilePreview(path, size, requireWorkspaceId());
        // task-78：`size` 提到 try 之外 —— catch 里的三态判定（①/③ 的分叉）需要它。
        // 它只是 `findFileSize` 在树里的读数（可能 undefined），不是权威。
        const size = findFileSize(path, owningRootId);
        try {
            const name = path.split("/").pop() || path,
                ext = name.split(".").pop()?.toLowerCase() || "";
            // PLAN-292 T6: images land as data URLs so FileEditor's ImagePreview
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
            // task-78：三态判据的唯一落点。`res.truncated` 是**实际给了多少**的证据，
            // 比用 size 猜区间权威（小文件也可能被预算截住）。
            openOutcomes.value.set(key, classifyOpenOutcome(size, null, res.truncated));
        } catch (e) {
            // task-59：打开**单个**文件失败不是「文件树加载失败」—— 树还在，别的文件照常能开。
            // 点名对象（文件名）+ 原因，走文件级通道。
            const { reason, code } = classifyFileOpReason(e);
            // task-78（Q-1116-21）：**先判这次打开给了用户什么**，再决定怎么呈现。
            // ① 不可解析 ⇒ 元信息页 + 「此格式不能预览」（不是错误）；
            // ② 太大 ⇒ 元信息 + 前 N 字节（不是错误）；
            // ③ 读不到 ⇒ **保持错误态**，元信息标「不可信」。
            // 这里是 ①/③ 的分叉点：`classifyFileOpReason` 已把二进制判成 `binary`，
            // 所以 ① 不是「分类缺失」而是「此前一律渲染成红条」——本卡改的是呈现。
            const outcome = classifyOpenOutcome(size, { reason, code });
            openOutcomes.value.set(key, outcome);
            if (outcome.state === "unparsable") {
                // ① 不可解析：**真的把它打开**，只是正文为空。
                // 此前这里直接落到 catch 的红条（`Failed to open`）⇒ 用户读到的是「打不开」，
                // 而事实是「文件在那儿，只是不能按文本预览」。开一个空壳条目，编辑器才能把
                // 元信息页渲染出来（这正是本卡①要改的「呈现错，不是分类缺失」）。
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
        if (event.kind === "snapshot_required") {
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
        // task-2091: the event envelope's rootId is the refresh key. No positional
        // fallback; an event without rootId is a legacy event for the default root.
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
     * <p><b>task-76：本函数是这个能力的**唯一**实现。</b>此前 `expandPathDirs`（本函数前身）
     * 与 `highlightFile` 各自抄了一遍同一算法、只差「含不含自身最后一段」—— 两份同形逻辑
     * 必然漂（本仓 `task-484` 已经吃过一次同样的亏）。合并成一个带 `includeSelf` 的实现。</p>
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
        // task-602：上下文已关闭（ws-less）时不得借口「mutation 落地」再发一轮树请求。
        if (treeContextClosed) return;
        expandPathDirs(keepExpandedDir ?? "");
        if (rootId && rootId !== defaultWorkingRootId.value) {
            await loadRootTree(rootId);
            return;
        }
        // PLAN-0365 (root cause C): if a load is already running, its result is
        // stale by definition (the mutation just landed). Register a pending
        // reload so the in-flight loadTree re-runs instead of the refresh being
        // swallowed by the `loading` early-return.
        if (loading.value) {
            loadTreePending += 1;
            loadedWorkspaceId.value = null;
            return;
        }
        loadedWorkspaceId.value = null;
        await loadTree();
    }

    async function renameNode(oldPath: string, newName: string, rootId?: string): Promise<boolean> {
        const trimmed = newName.trim();
        if (!trimmed || trimmed.includes("/")) {
            // task-59：校验拒绝也是「文件级」的（树没事），而且原文是英文硬编码 ⇒ 只给原因枚举。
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
                if (file) {
                    file.path = newPath;
                    file.name = trimmed;
                    openFiles.value.set(fileKey(owningRootId, newPath), file);
                }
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

    /**
     * 定位到 `path`（文件）：展开它的**祖先目录链**并（若已打开）设为当前文件。
     *
     * <p>task-76 收口：此前这里把**文件路径本身**也加进 `expandedPaths`，而 `expandedPaths`
     * 名义上是「展开的目录集合」。文件永远没有子项（`TreeNodeList.vue:150` 要求 `node.children`
     * 存在才渲染子级）⇒ 那条写入对渲染零影响、但错误语义会误导后来人（以为文件也可展开）。
     * 改为 `includeSelf: false`：只加祖先目录。</p>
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
     * task-76 裁定 A：**打开目录** = 定位到该目录（展开它自己 + 标记它）。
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

    function syncActiveFileToSession() {
        if (!sessionId.value || !activeFilePath.value) return;
        sessionStore.setFileContext(sessionId.value, {
            activeFilePath: activeFilePath.value,
            workspaceFiles: Array.from(openFiles.value.keys()),
        });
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

    const TEXT_EXTENSIONS = new Set([
        "md",
        "txt",
        "csv",
        "json",
        "yaml",
        "yml",
        "toml",
        "xml",
        "svg",
        "ts",
        "tsx",
        "js",
        "jsx",
        "mjs",
        "cjs",
        "py",
        "rs",
        "java",
        "go",
        "vue",
        "svelte",
        "css",
        "scss",
        "html",
        "sh",
        "bash",
        "sql",
        "log",
        "gitignore",
    ]);
    const MAX_WORKSPACE_FILE_BYTES = 64 * 1024 * 1024;

    function isTextualFile(file: File): boolean {
        if (file.type.startsWith("text/")) return true;
        if (
            file.type === "application/json" ||
            file.type === "application/xml" ||
            file.type === "application/yaml" ||
            file.type === "application/javascript" ||
            file.type === "application/x-yaml"
        )
            return true;
        const ext = file.name.split(".").pop()?.toLowerCase() || "";
        return TEXT_EXTENSIONS.has(ext);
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
        // B-4 (PLAN-262 decision 17): the CP /api/v1/files/split-pdf route does not
        // exist (openapi drift). Fail closed instead of letting the request 404.
        setFileOpError(
            { kind: "splitPdf", path, reason: "unavailable", code: null },
            "PDF splitting is temporarily unavailable: the backend endpoint is not deployed.",
        );
        logger.warn(
            "splitPdf requested but /api/v1/files/split-pdf has no CP implementation: " + path,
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

    /**
     * PLAN-0582 S3a (S2 audit P0-1): `openFiles` / `activeFilePath` are global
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
        // PLAN-0639 M2: root grouping is workspace-scoped too — a stale secondary root
        // tree must not leak into the next workspace's groups.
        expandedRootIds.value = new Set();
        collapsedRootIds.value = new Set();
        rootTrees.value = new Map();
        // `loadTreePending` is intentionally kept: a request queued while the previous
        // workspace was loading is drained for whatever workspace is current then.
    }

    return {
        sessionId,
        sessionAttachments,
        sessionFileContext,
        sessionAgents,
        fileTree,
        expandedPaths,
        loading,
        treeError,
        treeErrorKind,
        errorScope,
        fileOpError,
        openOutcomes,
        treeLoadedAt,
        clearFileOpError,
        workspaceRoots,
        isMultiRoot,
        defaultWorkingRootId,
        defaultRoot,
        rootBlockReason,
        rootSelectionBlocked,
        defaultRootHostPath,
        expandedRootIds,
        collapsedRootIds,
        rootTrees,
        isRootExpanded,
        toggleRoot,
        loadRootTree,
        refreshRootTree,
        rootTreeState,
        openFiles,
        activeFileKey,
        activeFileRootId,
        activeFilePath,
        activeDirPath,
        activeDirRootId,
        activeFile,
        openFileList,
        showImportDialog,
        uploadQueue,
        loadTree,
        refreshTree,
        toggleExpand,
        highlightFile,
        openDirectory,
        openFile,
        closeFile,
        updateFileContent,
        saveFile,
        reloadOpenFile,
        applyWorkspaceEvent,
        deleteNode,
        createFile,
        renameNode,
        moveNode,
        duplicateNode,
        createDirectory,
        refreshAfterMutation,
        closeTreeContext,
        openTreeContext,
        splitPdf,
        loadFullContent,
        openImportDialog,
        closeImportDialog,
        addToUploadQueue,
        removeFromUploadQueue,
        executeUpload,
        syncActiveFileToSession,
        resetWorkspaceScoped,
    };
});
