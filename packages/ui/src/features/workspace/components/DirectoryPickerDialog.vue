<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { api, ApiError } from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { causeErrorToastText } from "../../../lib/errorMessages";
import { validateField } from "../../../lib/formValidation";
import Dialog from "../../../components/ui/dialog/Dialog.vue";
import DialogContent from "../../../components/ui/dialog/DialogContent.vue";
import DialogHeader from "../../../components/ui/dialog/DialogHeader.vue";
import DialogTitle from "../../../components/ui/dialog/DialogTitle.vue";
import DialogDescription from "../../../components/ui/dialog/DialogDescription.vue";
import DialogFooter from "../../../components/ui/dialog/DialogFooter.vue";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";
import { FileText, FolderOpen, FolderPlus } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import {
    normalizeSourcePath,
    validateDirectoryName,
    type DirectoryNameError,
    type SourcePathError,
} from "./directoryPickerPath";

/**
 * 独立目录选择弹窗。主弹窗只保留已选路径，目录交互收敛到这一棵树。
 * 路径始终由 Runtime 解析（`listImportSources`），前端不拼接宿主机路径。
 */
interface SourceEntry {
    name: string;
    kind: string;
    readable: boolean;
    size: number;
    gitRepo?: boolean;
}

interface SystemRoot {
    path: string;
    label: string;
}

const props = withDefaults(
    defineProps<{
        open: boolean;
        initialPath?: string;
    }>(),
    {
        open: false,
        initialPath: "",
    },
);

const emit = defineEmits<{
    close: [];
    select: [path: string];
}>();

const t = useT();
const runtimeT = useRuntimeT();

const currentPath = ref(""),
    manualPath = ref(""),
    entries = ref<SourceEntry[]>([]),
    loading = ref(false),
    error = ref(""),
    manualPathError = ref(""),
    creating = ref(false),
    createOpen = ref(false),
    newDirectoryName = ref(""),
    createError = ref("");
const systemRoots = ref<SystemRoot[]>([]),
    rootsLoading = ref(false),
    rootsError = ref("");

/** 手输路径是必填绝对路径：接入 `workspaceForm.rootPath`（必填 + 控制字符 + 路径长度），不另编规则。 */
const tried = ref(false);
const manualPathValidation = computed(() =>
    validateField("workspaceForm.rootPath", manualPath.value, { touched: tried.value }),
);

const canGoUp = computed(() => parentPath(currentPath.value) !== "");
const currentParent = computed(() => parentPath(currentPath.value));
const canSelect = computed(
    () => currentPath.value.trim().length > 0 && !loading.value && !creating.value,
);
const newDirectoryIssue = computed(() => validateDirectoryName(newDirectoryName.value));
const canCreateDirectory = computed(
    () =>
        currentPath.value.trim().length > 0 &&
        !loading.value &&
        !creating.value &&
        newDirectoryIssue.value === null,
);

function joinPath(base: string, entryName: string): string {
    return `${base.replace(/[\\/]+$/, "")}/${entryName}`;
}

/** Returns "" at a system root (drive root or `/`), so the UI can hide `..`. */
function parentPath(path: string): string {
    const trimmed = path.replace(/[\\/]+$/, "");
    if (!trimmed || trimmed === "/") return "";
    if (/^[A-Za-z]:$/.test(trimmed)) return "";
    const separator = Math.max(trimmed.lastIndexOf("/"), trimmed.lastIndexOf("\\"));
    if (separator < 0) return "";
    const parent = trimmed.slice(0, separator);
    if (!parent) return trimmed.startsWith("/") ? "/" : "";
    if (/^[A-Za-z]:$/.test(parent)) return `${parent}\\`;
    return parent;
}

function readReason(cause: unknown): string {
    return causeErrorToastText(runtimeT, cause, t("workspace.sourceReadFailed"));
}

function sourcePathMessage(reason: SourcePathError): string {
    switch (reason) {
        case "empty":
            return t("workspace.sourcePathRequired");
        case "nestedDrive":
            return t("workspace.sourcePathNestedDrive");
        case "parentTraversal":
            return t("workspace.sourcePathParentTraversal");
        case "controlCharacter":
            return t("workspace.sourcePathControlCharacter");
        default:
            return t("workspace.sourcePathNotAbsolute");
    }
}

function directoryNameMessage(reason: DirectoryNameError): string {
    switch (reason) {
        case "empty":
            return t("workspace.directoryNameRequired");
        case "separator":
            return t("workspace.directoryNameSeparator");
        case "parent":
            return t("workspace.directoryNameParent");
        case "reserved":
            return t("workspace.directoryNameReserved");
        default:
            return t("workspace.directoryNameTrailing");
    }
}

async function browse(nextPath = currentPath.value) {
    const target = nextPath.trim();
    if (!target || loading.value) return;
    loading.value = true;
    error.value = "";
    try {
        const result = await api.listImportSources(target);
        currentPath.value = result.path;
        manualPath.value = result.path;
        entries.value = result.entries as SourceEntry[];
    } catch (cause) {
        error.value = readReason(cause);
        logger.error("Directory picker browse failed", cause);
    } finally {
        loading.value = false;
    }
}

async function browseManual() {
    tried.value = true;
    manualPathError.value = "";
    if (manualPathValidation.value.submitDisabled) return;
    const parsed = normalizeSourcePath(manualPath.value);
    if (parsed.path === null) {
        manualPathError.value = sourcePathMessage(parsed.error ?? "notAbsolute");
        return;
    }
    manualPath.value = parsed.path;
    await browse(parsed.path);
}

async function loadRoots() {
    if (rootsLoading.value) return;
    rootsLoading.value = true;
    rootsError.value = "";
    try {
        const discovered = await api.listImportSourceRoots();
        systemRoots.value = discovered.map((root) => ({ path: root.path, label: root.label }));
    } catch (cause) {
        systemRoots.value = [];
        rootsError.value = t("workspace.sourceReadFailed");
        logger.error("Directory picker root discovery failed", cause);
    } finally {
        rootsLoading.value = false;
    }
}

async function prepare() {
    currentPath.value = "";
    manualPath.value = "";
    entries.value = [];
    error.value = "";
    manualPathError.value = "";
    createError.value = "";
    createOpen.value = false;
    newDirectoryName.value = "";
    rootsError.value = "";
    if (systemRoots.value.length === 0) await loadRoots();
    const initial = props.initialPath.trim() || systemRoots.value[0]?.path || "";
    if (initial) await browse(initial);
}

function browseRoot(root: SystemRoot) {
    void browse(root.path);
}

function openEntry(entry: SourceEntry) {
    if (entry.kind !== "directory") return;
    void browse(joinPath(currentPath.value, entry.name));
}

function selectCurrent() {
    const path = currentPath.value.trim();
    if (!path) return;
    emit("select", path);
    emit("close");
}

function openCreateDirectory() {
    createOpen.value = true;
    createError.value = "";
    newDirectoryName.value = "";
}

async function createDirectory() {
    const shared = validateField("workspaceForm.name", newDirectoryName.value);
    if (shared.primaryIssue) {
        createError.value = t(shared.primaryIssue.messageKey);
        return;
    }
    const issue = newDirectoryIssue.value;
    if (issue !== null) {
        createError.value = directoryNameMessage(issue);
        return;
    }
    if (!currentPath.value.trim() || creating.value) return;
    creating.value = true;
    createError.value = "";
    try {
        const created = await api.createImportSourceDirectory(
            currentPath.value,
            newDirectoryName.value.trim(),
        );
        createOpen.value = false;
        newDirectoryName.value = "";
        await browse(created.path);
        if (!error.value) selectCurrent();
    } catch (cause) {
        createError.value =
            cause instanceof ApiError
                ? cause.problem.code === "DIRECTORY_NAME_INVALID"
                    ? t("workspace.directoryNameInvalid")
                    : cause.problem.code === "SOURCE_DIRECTORY_EXISTS"
                      ? t("workspace.directoryExists")
                      : readReason(cause)
                : readReason(cause);
        logger.error("Directory picker create failed", cause);
    } finally {
        creating.value = false;
    }
}

function handleOpenChange(value: boolean) {
    if (!value) emit("close");
}

function selectManualPath(event: FocusEvent) {
    (event.currentTarget as HTMLInputElement | null)?.select();
}

watch(
    () => props.open,
    (open) => {
        if (open) void prepare();
    },
    { immediate: true },
);
</script>

<template>
    <Dialog :open="open" @update:open="handleOpenChange">
        <DialogContent
            width="config"
            aria-modal="true"
            data-testid="directory-picker-dialog"
            class="z-[60] max-h-[85vh] overflow-y-auto"
        >
            <DialogHeader>
                <DialogTitle>{{ t("workspace.browseDirectory") }}</DialogTitle>
                <DialogDescription>{{ t("workspace.sourceBrowserHint") }}</DialogDescription>
            </DialogHeader>

            <div class="grid gap-3">
                <div class="flex items-center gap-2">
                    <Input
                        v-model="manualPath"
                        data-form-field="workspaceForm.rootPath"
                        data-testid="directory-picker-path"
                        class="font-mono text-xs"
                        :placeholder="t('workspace.sourcePathPlaceholder')"
                        :disabled="loading || creating"
                        :aria-invalid="manualPathError ? true : undefined"
                        @focus="selectManualPath"
                        @input="manualPathError = ''"
                        @keyup.enter="browseManual"
                    />
                    <Button
                        type="button"
                        variant="outline"
                        :disabled="loading || creating || manualPathValidation.submitDisabled"
                        data-testid="directory-picker-read"
                        @click="browseManual"
                    >
                        {{ t("workspace.readDirectory") }}
                    </Button>
                    <LoaderCircle
                        v-if="loading || rootsLoading"
                        class="size-3.5 shrink-0"
                        aria-hidden="true"
                    />
                </div>
                <p
                    v-if="manualPathError"
                    class="text-xs text-destructive"
                    data-testid="directory-picker-path-error"
                >
                    {{ manualPathError }}
                </p>
                <p
                    v-if="manualPathValidation.showError"
                    class="text-xs text-destructive"
                    data-testid="directory-picker-path-shared-error"
                >
                    {{ t(manualPathValidation.primaryIssue!.messageKey) }}
                </p>

                <div
                    v-if="systemRoots.length > 0"
                    data-testid="directory-picker-roots"
                    class="flex flex-wrap gap-2"
                >
                    <button
                        v-for="root in systemRoots"
                        :key="root.path"
                        type="button"
                        class="rounded border px-2 py-1 font-mono text-xs hover:bg-muted/50"
                        :disabled="loading || rootsLoading || creating"
                        @click="browseRoot(root)"
                    >
                        {{ root.label }}
                    </button>
                </div>
                <p
                    v-if="rootsError"
                    class="text-xs text-muted-foreground"
                    data-testid="directory-picker-roots-error"
                >
                    {{ rootsError }}
                </p>
                <p
                    class="truncate font-mono text-xs text-muted-foreground"
                    data-testid="directory-picker-current"
                >
                    {{ currentPath || t("workspace.sourceEmpty") }}
                </p>

                <div
                    data-testid="directory-picker-tree"
                    class="h-[clamp(16rem,45vh,24rem)] overflow-auto rounded-md border text-sm"
                    :aria-busy="loading || creating"
                >
                    <button
                        v-if="canGoUp"
                        type="button"
                        data-testid="directory-picker-up"
                        class="flex w-full items-center gap-2 border-b px-3 py-2 text-left hover:bg-muted/50"
                        :disabled="loading || creating"
                        @click="browse(currentParent)"
                    >
                        <span class="truncate">..</span>
                    </button>
                    <p
                        v-if="error"
                        class="p-3 text-sm text-destructive"
                        data-testid="directory-picker-error"
                    >
                        {{ error }}
                    </p>
                    <p
                        v-else-if="loading"
                        class="p-3 text-muted-foreground"
                        data-testid="directory-picker-loading"
                    >
                        {{ t("workspace.preflightChecking") }}
                    </p>
                    <p v-else-if="entries.length === 0" class="p-3 text-muted-foreground">
                        {{ t("workspace.sourceEmpty") }}
                    </p>
                    <button
                        v-for="entry in entries"
                        :key="entry.name"
                        type="button"
                        class="flex w-full items-center gap-2 border-b px-3 py-2 text-left last:border-0 hover:bg-muted/50 disabled:opacity-60"
                        :disabled="entry.kind !== 'directory' || loading || creating"
                        :data-entry-kind="entry.kind"
                        :data-entry-name="entry.name"
                        :data-git="entry.gitRepo === true ? 'true' : 'false'"
                        @click="openEntry(entry)"
                    >
                        <FolderOpen
                            v-if="entry.kind === 'directory'"
                            class="size-3.5 shrink-0"
                            aria-hidden="true"
                        />
                        <FileText v-else class="size-3.5 shrink-0" aria-hidden="true" />
                        <span class="truncate">{{ entry.name }}</span>
                        <span
                            v-if="entry.gitRepo === true"
                            data-testid="directory-picker-entry-git"
                            class="ml-auto shrink-0 rounded border px-1.5 py-0.5 text-xs font-medium"
                        >
                            Git
                        </span>
                    </button>
                </div>
                <div v-if="createOpen" class="grid gap-2 rounded-md border p-2">
                    <p class="text-xs font-medium">{{ t("workspace.newDirectoryTitle") }}</p>
                    <div class="flex gap-2">
                        <Input
                            v-model="newDirectoryName"
                            data-form-field="workspaceForm.name"
                            data-testid="directory-picker-new-name"
                            :placeholder="t('workspace.newDirectoryPlaceholder')"
                            :disabled="loading || creating"
                            @keyup.enter="createDirectory"
                        />
                        <Button
                            type="button"
                            data-testid="directory-picker-new-confirm"
                            :disabled="!canCreateDirectory"
                            @click="createDirectory"
                        >
                            {{ t("workspace.createDirectory") }}
                        </Button>
                    </div>
                    <p
                        v-if="newDirectoryIssue"
                        class="text-xs text-muted-foreground"
                        data-testid="directory-picker-new-hint"
                    >
                        {{ directoryNameMessage(newDirectoryIssue) }}
                    </p>
                    <p
                        v-if="createError"
                        class="text-xs text-destructive"
                        data-testid="directory-picker-new-error"
                    >
                        {{ createError }}
                    </p>
                </div>
            </div>

            <DialogFooter>
                <Button variant="ghost" @click="emit('close')">{{ t("workspace.cancel") }}</Button>
                <Button
                    type="button"
                    variant="outline"
                    data-testid="directory-picker-new"
                    :disabled="loading || rootsLoading || creating || !currentPath.trim()"
                    @click="openCreateDirectory"
                >
                    <FolderPlus class="size-3.5" aria-hidden="true" />
                    {{ t("workspace.newDirectory") }}
                </Button>
                <Button
                    type="button"
                    data-testid="directory-picker-use"
                    :disabled="!canSelect"
                    @click="selectCurrent"
                >
                    {{ t("workspace.useThisDirectory") }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
