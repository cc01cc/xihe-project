import type { ComputedRef, Ref } from "vue";
import type { ApiWorkspaceRoot } from "../../../composables/api";
import type { FileNode, OpenFile, UploadItem } from "../../../types";
import type { ErrorScope, FileOpError, TreeErrorKind } from "../lib/fileOpError";
import type { OpenOutcome } from "../lib/openOutcome";
import type { RootTreeState } from "./workspaceTreeModel";

/** 预览型图片后缀：二进制读取后包成 data URL，不进文本预览。 */
export const IMAGE_PREVIEW_EXTENSIONS = new Set(["png", "jpg", "jpeg", "gif", "webp"]);

/** 单文件上限，与 file tool 的 64 MiB 同源。 */
export const MAX_WORKSPACE_FILE_BYTES = 64 * 1024 * 1024;

/**
 * store 的响应式状态面。
 *
 * <p>契约：三个动作模块拿到的是 `defineStore` setup 体内构造的**同一批** ref / Map ——
 * 不做 `.value` 快照，也不允许模块自建 `ref()`（否则多窗口/多实例各持一份闭包）。
 * 本模块只有类型与常量，没有状态。</p>
 */
export interface WorkspaceStoreState {
    /** 声明根的派生面（`lib/workspaceContext.ts` 与登录态合成）。 */
    workspaceRoots: ComputedRef<ApiWorkspaceRoot[]>;
    isMultiRoot: ComputedRef<boolean>;
    defaultWorkingRootId: ComputedRef<string | null>;
    defaultRoot: ComputedRef<ApiWorkspaceRoot | null>;
    /** 当前 Session 身份（`syncActiveFileToSession` 用）。 */
    sessionId: ComputedRef<string | null>;
    /** 文件树与树级/文件级错误通道。 */
    fileTree: Ref<FileNode[]>;
    expandedPaths: Ref<Set<string>>;
    loading: Ref<boolean>;
    treeError: Ref<string | null>;
    treeErrorKind: Ref<TreeErrorKind>;
    errorScope: Ref<ErrorScope | null>;
    fileOpError: Ref<FileOpError | null>;
    treeLoadedAt: Ref<number | null>;
    /** 多根分组的展开/收起选择与惰性根树缓存。 */
    expandedRootIds: Ref<Set<string>>;
    collapsedRootIds: Ref<Set<string>>;
    rootTrees: Ref<Map<string, RootTreeState>>;
    /** 打开的文件、当前定位与「打开结果」三分流。 */
    openFiles: Ref<Map<string, OpenFile>>;
    openOutcomes: Ref<Map<string, OpenOutcome>>;
    activeFile: ComputedRef<OpenFile | null>;
    openFileList: ComputedRef<OpenFile[]>;
    activeFileKey: Ref<string | null>;
    activeFileRootId: Ref<string | null>;
    activeFilePath: Ref<string | null>;
    activeDirPath: Ref<string | null>;
    activeDirRootId: Ref<string | null>;
    /** 导入对话框与上传队列。 */
    showImportDialog: Ref<boolean>;
    uploadQueue: Ref<UploadItem[]>;
}

/**
 * 已加载标记（`loadedWorkspaceId` / `loadedRootId`）：**故意不进 store 返回面**，
 * 只服务陈旧丢弃与「同 id 不重拉」判据。
 */
export interface WorkspaceTreeMarks {
    loadedWorkspaceId: Ref<string | null>;
    loadedRootId: Ref<string | null>;
}

/**
 * 跨模块可变的原语计数/开关。`let` 原语按值传会散成多份，按 `chat.ts` 的
 * `recoveryGenerationState = { value: 0 }` 惯例收进一个持有对象，setup 体内只此一份。
 */
export interface WorkspaceMutableState {
    /** 身份代次（`workspaceId` 每变化一次算一代）。 */
    identityGen: number;
    /** `loadTree` 因身份缺失被挡住时所在的代次；只在「上一代」上重入。 */
    resumeGen: number | null;
    /** load 在途时到来的刷新请求计数，由在途 load 自己排空。 */
    loadTreePending: number;
    /** ws-less（独立会话）上下文关闭树加载面。 */
    treeContextClosed: boolean;
}
