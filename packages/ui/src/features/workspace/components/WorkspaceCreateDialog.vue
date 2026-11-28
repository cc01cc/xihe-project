<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useAuthStore } from "../../../stores/auth";
import { api, ApiError, type MxcInstallSnapshot } from "../../../composables/api";
import type {
    WorkspaceBackendMaturity,
    WorkspaceCapabilityPreflight,
    WorkspaceDirectAttachExecutionMode,
    WorkspaceStorageMode,
} from "../../../types";
import { logger } from "../../../lib/logger";
import { validateField } from "../../../lib/formValidation";
import { writeTabWorkspace } from "../../../lib/workspaceContext";
import { toast } from "vue-sonner";
import Dialog from "../../../components/ui/dialog/Dialog.vue";
import DialogContent from "../../../components/ui/dialog/DialogContent.vue";
import DialogHeader from "../../../components/ui/dialog/DialogHeader.vue";
import DialogTitle from "../../../components/ui/dialog/DialogTitle.vue";
import DialogDescription from "../../../components/ui/dialog/DialogDescription.vue";
import DialogFooter from "../../../components/ui/dialog/DialogFooter.vue";
import DirectoryPickerDialog from "./DirectoryPickerDialog.vue";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";
import { Checkbox } from "../../../components/ui/checkbox";
import { FolderOpen, LoaderCircle, ShieldAlert, X } from "@lucide/vue";

/**
 * task-957：单份配置同页，字段联动代替四步分页；`WorkspaceDialogs.spec.ts` 以
 * `workspace-step-` 页面数 == 1 为结构判据。
 *
 * R48：打开即从系统根列目录，手输路径保留；目录始终由 Runtime 解析，前端不伪造宿主机路径。
 */
interface RootDraft {
    id: string;
    path: string;
}

const props = withDefaults(
    defineProps<{
        open: boolean;
    }>(),
    {
        open: false,
    },
);

const emit = defineEmits<{
    close: [];
    created: [workspaceId: string];
}>();

const { t } = useI18n();
const auth = useAuthStore();

/**
 * PLAN-0612 M4.3 / PLAN-0618：托管副本的 Docker 后端冻结，产品面不再提供该选项。
 * 于是「存储方式」只有一个合法取值 —— 按 R42 第 5 条不单独占一页，直接预置为
 * `direct_attach` 并用一行页脚说明（`workspace.directAttachDesc` 已含「当前唯一可用方式」）。
 */
const managedImportAvailable = false;
const storageMode = ref<WorkspaceStorageMode>("direct_attach");
const executionMode = ref<WorkspaceDirectAttachExecutionMode>("windows-mxc"),
    name = ref(""),
    description = ref("");
const saving = ref(false),
    submitError = ref(""),
    idempotencyKey = ref<string | null>(null);

// R45/R49: CP already stores WorkspaceRoot rows by position; the dialog can declare many roots.
// task-1442：目录只从独立 picker 进入，主弹窗不再持有空行或内联浏览器。
const roots = ref<RootDraft[]>([]);
const pickerOpen = ref(false);

// Runtime capability preflight (direct-attach only, aggregated across roots).
const preflightLoading = ref(false),
    preflightError = ref("");
const mxcPreflight = ref<WorkspaceCapabilityPreflight | null>(null);
const hostPreflight = ref<WorkspaceCapabilityPreflight | null>(null);

// task-992: product-managed MXC install (state/version/size + one-click install).
const mxcInstall = ref<MxcInstallSnapshot | null>(null);
const mxcInstallLoading = ref(false);
const mxcInstalling = ref(false);
const mxcInstallError = ref("");

const hostRiskAck = ref(false);
const nameTouched = ref(false),
    descriptionTouched = ref(false),
    rootsTouched = ref(false);

const isDirectAttach = computed(() => storageMode.value === "direct_attach");
const mxcAvailable = computed(() => mxcPreflight.value?.available === true);
const hostAvailable = computed(() => hostPreflight.value?.available === true);
const validRootPaths = computed(() => roots.value.map((root) => root.path.trim()).filter(Boolean));
const hasRootPath = computed(() => validRootPaths.value.length > 0);

// R13/R24: instant, shared-rule validation (no blur gate).
const nameValidation = computed(() =>
    validateField("workspaceForm.name", name.value, { touched: nameTouched.value }),
);
const descriptionValidation = computed(() =>
    validateField("workspaceForm.description", description.value, {
        touched: descriptionTouched.value,
    }),
);
const rootValidations = computed(() =>
    roots.value.map((root) =>
        validateField("workspaceForm.rootPath", root.path, {
            touched: rootsTouched.value || root.path.length > 0,
        }),
    ),
);
const rootIssue = computed(
    () => rootValidations.value.find((validation) => validation.showError)?.primaryIssue ?? null,
);

/**
 * task-1019：提交按钮被禁用时必须说清原因。
 *
 * 改动前只有字段级红字，而「多加了一个空目录行」这种状态是**静默**的：该行没被触碰
 * （`rootsTouched=false` 且路径为空）⇒ 字段红字不显示，但 `submitDisabled` 已经为 true
 * ⇒ 按钮变灰且页面上找不到任何解释（冻结构建实测：目录/名称/后端全部就绪仍不能创建）。
 * 这里把 canSubmit 的各分支按同一顺序复述一遍，只输出**第一条**阻塞原因。
 */
const submitBlockReason = computed(() => {
    if (saving.value) return t("workspace.submitBlockedSaving");
    if (nameValidation.value.submitDisabled) {
        const issue = nameValidation.value.primaryIssue;
        return issue ? t(issue.messageKey) : t("workspace.submitBlockedName");
    }
    if (descriptionValidation.value.submitDisabled) {
        const issue = descriptionValidation.value.primaryIssue;
        return issue ? t(issue.messageKey) : t("workspace.submitBlockedDescription");
    }
    if (isDirectAttach.value) {
        const emptyIndex = roots.value.findIndex((root) => !root.path.trim());
        if (emptyIndex >= 0) {
            return t("workspace.submitBlockedEmptyRoot", { index: emptyIndex + 1 });
        }
        const invalidIndex = rootValidations.value.findIndex(
            (validation) => validation.submitDisabled,
        );
        if (invalidIndex >= 0) {
            const issue = rootValidations.value[invalidIndex]?.primaryIssue;
            return t("workspace.submitBlockedInvalidRoot", {
                index: invalidIndex + 1,
                reason: issue ? t(issue.messageKey) : t("workspace.capabilityUnknownReason"),
            });
        }
        if (!hasRootPath.value) return t("workspace.submitBlockedNoRoot");
        if (!executionSelectionValid.value) {
            return t("workspace.submitBlockedBackend", { mode: executionModeLabel.value });
        }
    }
    if (executionMode.value === "windows-host" && !hostRiskAck.value) {
        return t("workspace.hostRiskAckRequired");
    }
    return "";
});

const mxcCardDisabled = computed(() => {
    if (!isDirectAttach.value) return false;
    return preflightLoading.value || !hasRootPath.value || !mxcAvailable.value;
});

const hostCardDisabled = computed(() => {
    if (!isDirectAttach.value) return false;
    return preflightLoading.value || !hasRootPath.value || !hostAvailable.value;
});

const executionSelectionValid = computed(() => {
    if (!isDirectAttach.value) return true;
    if (!hasRootPath.value) return false;
    return executionMode.value === "windows-mxc" ? mxcAvailable.value : hostAvailable.value;
});

const showMxcGuidance = computed(
    () =>
        isDirectAttach.value &&
        !preflightLoading.value &&
        mxcPreflight.value !== null &&
        !mxcAvailable.value,
);

/** Only offer the installer when it can actually work: no fake buttons. */
const showMxcInstallCta = computed(
    () =>
        isDirectAttach.value &&
        !preflightLoading.value &&
        !mxcAvailable.value &&
        mxcInstall.value?.state === "missing" &&
        mxcInstall.value?.installSupported === true,
);
const mxcVersionLabel = computed(
    () => mxcInstall.value?.managedVersion ?? mxcInstall.value?.pinnedVersion ?? "—",
);
const mxcSizeMb = computed(() =>
    Math.round((mxcInstall.value?.downloadSizeBytes ?? 0) / (1024 * 1024)),
);

const storageModeLabel = computed(() =>
    isDirectAttach.value ? t("workspace.directAttach") : t("workspace.managedImport"),
);

const executionModeLabel = computed(() => {
    // Managed import stays on the implemented backend contract (docker only);
    // the Docker execution line is postponed, so it is shown as such, not as MXC.
    if (!isDirectAttach.value) return t("workspace.executionModeDocker");
    return executionMode.value === "windows-mxc"
        ? t("workspace.executionModeMxc")
        : t("workspace.executionModeHost");
});

const activePreflight = computed(() =>
    executionMode.value === "windows-mxc" ? mxcPreflight.value : hostPreflight.value,
);

const executionMaturity = computed(() => {
    if (!isDirectAttach.value) return "—";
    return maturityLabel(activePreflight.value?.maturity);
});

const executionAvailability = computed(() => {
    if (!isDirectAttach.value) return t("workspace.dockerPostponed");
    const preflight = activePreflight.value;
    if (!preflight) return t("workspace.capabilityUnknown");
    if (preflight.available) return t("workspace.capabilityAvailable");
    return `${t("workspace.capabilityUnavailable")} · ${preflight.reason ?? t("workspace.capabilityUnknownReason")}`;
});

/**
 * task-1442：只有「目录已选且 preflight 有结果」才算检测完成。
 * 未检测时摘要不渲染成熟度/可用状态，避免把 pending 显示成故障态的「能力未知」。
 */
const capabilityDetected = computed(
    () => !isDirectAttach.value || (hasRootPath.value && activePreflight.value !== null),
);

const capabilitySummaryHint = computed(() => {
    if (!hasRootPath.value) return t("workspace.capabilityPendingHint");
    if (preflightLoading.value) return t("workspace.preflightChecking");
    if (preflightError.value) return preflightError.value;
    return t("workspace.capabilityPendingHint");
});

const canSubmit = computed(() => {
    if (saving.value) return false;
    if (nameValidation.value.submitDisabled) return false;
    if (descriptionValidation.value.submitDisabled) return false;
    if (isDirectAttach.value) {
        if (rootValidations.value.some((validation) => validation.submitDisabled)) return false;
        if (!executionSelectionValid.value) return false;
    }
    if (executionMode.value === "windows-host" && !hostRiskAck.value) return false;
    return true;
});

function createRoot(path = ""): RootDraft {
    return { id: globalThis.crypto.randomUUID(), path };
}

function maturityLabel(maturity: WorkspaceBackendMaturity | undefined | null): string {
    if (maturity === "experimental") return t("workspace.maturityExperimental");
    if (maturity === "preview") return t("workspace.maturityPreview");
    if (maturity === "stable") return t("workspace.maturityStable");
    return t("workspace.capabilityUnknown");
}

function reset() {
    storageMode.value = managedImportAvailable ? "managed_import" : "direct_attach";
    executionMode.value = "windows-mxc";
    name.value = "";
    description.value = "";
    saving.value = false;
    submitError.value = "";
    idempotencyKey.value = null;
    roots.value = [];
    pickerOpen.value = false;
    preflightLoading.value = false;
    preflightError.value = "";
    mxcPreflight.value = null;
    hostPreflight.value = null;
    hostRiskAck.value = false;
    nameTouched.value = false;
    descriptionTouched.value = false;
    rootsTouched.value = false;
}

function preflightReason(cause: unknown): string {
    if (cause instanceof ApiError) {
        if (cause.problem.code === "RUNTIME_UNAVAILABLE") return t("workspace.runtimeUnavailable");
        if (cause.problem.code === "INVALID_EXECUTION_MODE")
            return t("workspace.preflightInvalidMode");
        if (cause.problem.code === "INVALID_HOST_PATH")
            return t("workspace.preflightInvalidHostPath");
        return cause.problem.detail || cause.message;
    }
    return cause instanceof Error ? cause.message : t("workspace.preflightFailed");
}

function createReason(cause: unknown): string {
    if (cause instanceof ApiError) {
        if (cause.problem.code === "RUNTIME_UNAVAILABLE") return t("workspace.runtimeUnavailable");
        if (cause.problem.code === "DIRECT_ATTACH_UNAVAILABLE")
            return t("workspace.directAttachUnavailable");
        if (cause.problem.code === "IDEMPOTENCY_KEY_REUSE")
            return t("workspace.idempotencyConflict");
        return cause.problem.detail || cause.message;
    }
    return cause instanceof Error ? cause.message : t("workspace.createFailed");
}

function openPicker() {
    pickerOpen.value = true;
}

/**
 * task-1442：picker 返回路径后只登记为只读条目；重复选择同一目录时不再新增。
 * 目录变更后重跑 preflight；不改写执行后端（不自动回退到宿主）。
 */
function onDirectorySelected(path: string) {
    const normalized = path.trim();
    if (!normalized) return;
    rootsTouched.value = true;
    if (roots.value.some((root) => root.path === normalized)) {
        pickerOpen.value = false;
        return;
    }
    roots.value.push(createRoot(normalized));
    pickerOpen.value = false;
    void runPreflight();
}

function removeRoot(root: RootDraft) {
    roots.value = roots.value.filter((item) => item.id !== root.id);
    void runPreflight();
}

function aggregatePreflights(
    results: WorkspaceCapabilityPreflight[],
): WorkspaceCapabilityPreflight | null {
    if (results.length === 0) return null;
    if (results.every((preflight) => preflight.available)) return results[0]!;
    return results.find((preflight) => !preflight.available) ?? results[0]!;
}

function mxcInstallReason(cause: unknown): string {
    if (cause instanceof ApiError) {
        return cause.problem.detail || cause.problem.code;
    }
    return String(cause);
}

/** task-992: read the install snapshot (never blocks creation; failure only disables the CTA). */
async function refreshMxcInstall() {
    mxcInstallLoading.value = true;
    mxcInstallError.value = "";
    try {
        mxcInstall.value = await api.getMxcInstallSnapshot();
    } catch (cause) {
        mxcInstall.value = null;
        mxcInstallError.value = mxcInstallReason(cause);
        logger.warn("MXC install snapshot failed", cause);
    } finally {
        mxcInstallLoading.value = false;
    }
}

/**
 * task-992: one-click managed install. On success the capability preflight is re-run so the
 * MXC card flips to available without a page refresh; on failure the MXC option stays
 * unavailable and host execution remains selectable (a failed install never blocks creation).
 */
async function installManagedMxc() {
    if (mxcInstalling.value) return;
    mxcInstalling.value = true;
    mxcInstallError.value = "";
    try {
        mxcInstall.value = await api.installManagedMxc();
        await runPreflight();
    } catch (cause) {
        mxcInstallError.value = mxcInstallReason(cause);
        logger.error("Managed MXC install failed", cause);
        void refreshMxcInstall();
    } finally {
        mxcInstalling.value = false;
    }
}

async function runPreflight() {
    const paths = validRootPaths.value;
    if (!isDirectAttach.value || paths.length === 0) {
        mxcPreflight.value = null;
        hostPreflight.value = null;
        preflightError.value = "";
        return;
    }
    preflightLoading.value = true;
    preflightError.value = "";
    mxcPreflight.value = null;
    hostPreflight.value = null;
    try {
        const pairs = await Promise.all(
            paths.map((hostPath) =>
                Promise.all([
                    api.preflightDirectAttach({
                        hostPath,
                        executionMode: "windows-mxc",
                    }),
                    api.preflightDirectAttach({
                        hostPath,
                        executionMode: "windows-host",
                    }),
                ]),
            ),
        );
        mxcPreflight.value = aggregatePreflights(pairs.map((pair) => pair[0]));
        hostPreflight.value = aggregatePreflights(pairs.map((pair) => pair[1]));
        // task-1019：不再在每次 preflight 后强制切回 MXC。默认值在 reset() 里给，
        // 用户显式选过的后端必须保留；「不自动回退到宿主」的约束只针对**自动**切换，
        // 这里唯一允许的调整是：当前选中的后端不可用而另一个可用（见 picker 选择后的 preflight）。
    } catch (cause) {
        preflightError.value = preflightReason(cause);
        logger.error("Workspace capability preflight failed", cause);
    } finally {
        preflightLoading.value = false;
    }
}

function chooseExecutionMode(mode: WorkspaceDirectAttachExecutionMode) {
    if (isDirectAttach.value) {
        if (mode === "windows-mxc" && !mxcAvailable.value) return;
        if (mode === "windows-host" && !hostAvailable.value) return;
    }
    executionMode.value = mode;
    submitError.value = "";
}

/** Explicit user action from the MXC-unavailable guidance; never applied automatically. */
function switchToHostExecution() {
    if (isDirectAttach.value && !hostAvailable.value) return;
    executionMode.value = "windows-host";
}

function mxcCardStatus(): string {
    if (!isDirectAttach.value) return t("workspace.managedExecutionUnknown");
    if (preflightLoading.value) return t("workspace.preflightChecking");
    if (!hasRootPath.value) return t("workspace.capabilityPendingHint");
    const preflight = mxcPreflight.value;
    if (!preflight) return t("workspace.capabilityUnknown");
    return preflight.available
        ? t("workspace.capabilityAvailable")
        : `${t("workspace.capabilityUnavailable")} · ${preflight.reason ?? t("workspace.capabilityUnknownReason")}`;
}

function hostCardStatus(): string {
    if (!isDirectAttach.value) return t("workspace.managedExecutionUnknown");
    if (preflightLoading.value) return t("workspace.preflightChecking");
    if (!hasRootPath.value) return t("workspace.capabilityPendingHint");
    const preflight = hostPreflight.value;
    if (!preflight) return t("workspace.capabilityUnknown");
    return preflight.available
        ? t("workspace.capabilityAvailable")
        : `${t("workspace.capabilityUnavailable")} · ${preflight.reason ?? t("workspace.capabilityUnknownReason")}`;
}

async function handleCreate() {
    if (!canSubmit.value) return;
    saving.value = true;
    submitError.value = "";
    idempotencyKey.value ??= globalThis.crypto.randomUUID();
    try {
        const ws = await api.createWorkspace({
            name: name.value.trim(),
            description: description.value.trim() || null,
            storageMode: storageMode.value,
            ...(isDirectAttach.value
                ? {
                      executionMode: executionMode.value,
                      roots: validRootPaths.value.map((path) => ({ path })),
                      ...(executionMode.value === "windows-host"
                          ? { acknowledgeNoIsolation: hostRiskAck.value }
                          : {}),
                  }
                : {}),
            idempotencyKey: idempotencyKey.value,
        });
        auth.workspace = ws;
        writeTabWorkspace(ws);
        toast.success(t("workspace.createdToast"));
        emit("created", ws.id);
        emit("close");
        reset();
    } catch (cause) {
        submitError.value = createReason(cause);
        logger.error("Create workspace failed", cause);
        toast.error(submitError.value);
    } finally {
        saving.value = false;
    }
}

function handleOpenChange(value: boolean) {
    if (!value) emit("close");
}

watch(
    () => props.open,
    (open) => {
        if (!open) {
            pickerOpen.value = false;
            return;
        }
        reset();
        void refreshMxcInstall();
    },
    { immediate: true },
);
</script>

<template>
    <Dialog :open="open" @update:open="handleOpenChange">
        <DialogContent
            width="config"
            aria-modal="true"
            data-testid="workspace-create-dialog"
            class="max-h-[85vh] overflow-y-auto"
        >
            <DialogHeader>
                <DialogTitle>{{ t("workspace.addWorkspaceTitle") }}</DialogTitle>
                <DialogDescription>{{ t("workspace.addWorkspaceDesc") }}</DialogDescription>
            </DialogHeader>

            <!-- R43: one page for one configuration. `workspace-step-config` is the only
                 element whose testid starts with `workspace-step-`; the structural test
                 counts them, so a step-by-step rewrite fails mechanically. -->
            <div data-testid="workspace-step-config" class="grid gap-5">
                <section class="grid gap-2" data-testid="workspace-config-storage">
                    <!-- PLAN-0612 M4.3 / 2026-10-31 裁定: the workspace Docker execution backend
                         counts as frozen, so the product surface must not offer it at all. The
                         entry is hidden (not merely disabled): an unavailable option with a live
                         click handler invites the user to reach the container-creation error. -->
                    <!-- task-1019：冻结的托管副本不再占首屏，折叠为一段「高级说明」；
                         首屏只剩真正可用的那一种方式。 -->
                    <details
                        v-if="!managedImportAvailable"
                        data-testid="workspace-storage-managed-frozen"
                        class="rounded-md border border-dashed p-3"
                    >
                        <summary
                            class="cursor-pointer text-sm font-medium text-muted-foreground select-none"
                        >
                            {{ t("workspace.storageAdvanced") }} ·
                            {{ t("workspace.managedImport") }}
                            <span class="font-normal"
                                >（{{ t("workspace.managedImportFrozen") }}）</span
                            >
                        </summary>
                        <p class="mt-2 text-xs text-muted-foreground">
                            {{ t("workspace.managedImportFrozenHint") }}
                        </p>
                    </details>
                    <button
                        v-else
                        type="button"
                        data-testid="workspace-storage-managed"
                        class="rounded-md border p-3 text-left transition-colors hover:bg-accent"
                    >
                        <span class="block text-sm font-semibold">{{
                            t("workspace.managedImport")
                        }}</span>
                        <span class="mt-1 block text-xs text-muted-foreground">{{
                            t("workspace.managedImportDesc")
                        }}</span>
                    </button>
                    <!-- R42 #5: the only legal storage mode is preset; one footer line explains it
                         instead of giving it a page of its own. -->
                    <p
                        data-testid="workspace-storage-single-option"
                        class="text-xs text-muted-foreground"
                    >
                        {{ t("workspace.directAttachDesc") }}
                    </p>
                </section>

                <section v-if="isDirectAttach" class="grid gap-2" data-testid="workspace-roots">
                    <div class="flex items-center justify-between gap-2">
                        <p class="text-sm font-medium">{{ t("workspace.rootsTitle") }}</p>
                        <Button
                            type="button"
                            variant="outline"
                            data-testid="workspace-root-add"
                            @click="openPicker"
                        >
                            <FolderOpen class="size-3.5" aria-hidden="true" />
                            {{ t("workspace.addRoot") }}
                        </Button>
                    </div>
                    <p
                        v-if="roots.length === 0"
                        class="text-xs text-muted-foreground"
                        data-testid="workspace-roots-empty"
                    >
                        {{ t("workspace.rootsEmptyHint") }}
                    </p>
                    <div v-else data-testid="workspace-root-list" class="grid gap-2">
                        <div
                            v-for="(root, index) in roots"
                            :key="root.id"
                            data-testid="workspace-root-row"
                            class="flex items-center gap-2 rounded-md border p-1.5"
                        >
                            <span class="w-5 shrink-0 text-center text-xs text-muted-foreground">
                                {{ index + 1 }}
                            </span>
                            <span
                                data-testid="workspace-root-path"
                                class="min-w-0 flex-1 truncate font-mono text-xs"
                                :title="root.path"
                            >
                                {{ root.path }}
                            </span>
                            <Button
                                type="button"
                                variant="ghost"
                                class="shrink-0"
                                data-testid="workspace-root-remove"
                                :aria-label="t('workspace.removeDirectory')"
                                @click="removeRoot(root)"
                            >
                                <X class="size-3.5" aria-hidden="true" />
                            </Button>
                        </div>
                    </div>
                    <p
                        v-if="rootIssue"
                        class="text-xs text-destructive"
                        data-testid="workspace-root-error"
                    >
                        {{ t(rootIssue.messageKey) }}
                    </p>
                </section>

                <section
                    v-if="isDirectAttach"
                    data-testid="workspace-execution-section"
                    class="grid gap-3"
                >
                    <p class="text-sm font-medium">{{ t("workspace.executionBackend") }}</p>
                    <p v-if="preflightLoading" class="text-xs text-muted-foreground">
                        {{ t("workspace.preflightChecking") }}
                    </p>
                    <p
                        v-if="preflightError"
                        class="text-sm text-destructive"
                        data-testid="workspace-preflight-error"
                    >
                        {{ preflightError }}
                    </p>

                    <button
                        type="button"
                        data-testid="workspace-execution-mode-mxc"
                        class="rounded-md border p-3 text-left transition-colors hover:bg-accent disabled:cursor-not-allowed disabled:opacity-60"
                        :class="executionMode === 'windows-mxc' ? 'border-primary' : ''"
                        :disabled="mxcCardDisabled"
                        :aria-pressed="executionMode === 'windows-mxc'"
                        @click="chooseExecutionMode('windows-mxc')"
                    >
                        <span class="flex items-center gap-2 text-sm font-semibold">
                            {{ t("workspace.executionModeMxc") }}
                            <span
                                v-if="mxcPreflight?.maturity === 'experimental'"
                                class="rounded border border-amber-500/40 px-1.5 py-0.5 text-xs font-normal text-amber-600"
                            >
                                {{ t("workspace.maturityExperimental") }}
                            </span>
                        </span>
                        <span
                            class="mt-1 block text-xs text-muted-foreground"
                            data-testid="workspace-execution-mxc-status"
                            >{{ mxcCardStatus() }}</span
                        >
                        <span
                            v-if="mxcInstall?.state === 'managed' && mxcInstall.managedVersion"
                            class="mt-1 block text-xs text-muted-foreground"
                            data-testid="workspace-mxc-managed-version"
                            >{{
                                t("workspace.mxcInstalledVersion", {
                                    version: mxcInstall.managedVersion,
                                })
                            }}</span
                        >
                    </button>

                    <div
                        v-if="showMxcGuidance"
                        data-testid="workspace-mxc-guidance"
                        class="rounded-md border border-amber-500/40 bg-amber-50/60 p-3 dark:bg-amber-950/30"
                    >
                        <p class="text-xs text-muted-foreground">
                            {{ t("workspace.mxcUnavailableGuidance") }}
                        </p>
                        <!-- task-992: managed installer. Version + size are shown so the
                             download is never a surprise; a blank source is stated, not faked. -->
                        <div
                            v-if="mxcInstall"
                            class="mt-2 grid gap-1"
                            data-testid="workspace-mxc-install"
                        >
                            <Button
                                v-if="showMxcInstallCta"
                                type="button"
                                variant="outline"
                                data-testid="workspace-mxc-install-cta"
                                :disabled="mxcInstalling || mxcInstallLoading"
                                @click="installManagedMxc"
                            >
                                {{
                                    mxcInstalling
                                        ? t("workspace.mxcInstalling")
                                        : t("workspace.mxcInstallCta", {
                                              version: mxcVersionLabel,
                                              size: mxcSizeMb,
                                          })
                                }}
                            </Button>
                            <p
                                v-else-if="
                                    mxcInstall.state === 'missing' &&
                                    mxcInstall.installSupported === false
                                "
                                class="text-xs text-muted-foreground"
                                data-testid="workspace-mxc-source-missing"
                            >
                                {{ t("workspace.mxcSourceNotConfigured") }}
                            </p>
                            <p
                                v-if="mxcInstallError"
                                class="text-xs text-destructive"
                                data-testid="workspace-mxc-install-error"
                            >
                                {{ t("workspace.mxcInstallFailed") }}: {{ mxcInstallError }}
                            </p>
                        </div>
                        <Button
                            type="button"
                            variant="outline"
                            class="mt-2"
                            data-testid="workspace-switch-to-host"
                            :disabled="!hostAvailable"
                            @click="switchToHostExecution"
                        >
                            {{ t("workspace.switchToHostExecution") }}
                        </Button>
                    </div>

                    <button
                        type="button"
                        data-testid="workspace-execution-mode-host"
                        class="rounded-md border p-3 text-left transition-colors hover:bg-accent disabled:cursor-not-allowed disabled:opacity-60"
                        :class="executionMode === 'windows-host' ? 'border-primary' : ''"
                        :disabled="hostCardDisabled"
                        :aria-pressed="executionMode === 'windows-host'"
                        @click="chooseExecutionMode('windows-host')"
                    >
                        <span class="flex items-center gap-2 text-sm font-semibold">
                            <ShieldAlert class="size-3.5 text-amber-600" aria-hidden="true" />
                            {{ t("workspace.executionModeHost") }}
                        </span>
                        <span class="mt-1 block text-xs text-muted-foreground">{{
                            t("workspace.hostBackendDesc")
                        }}</span>
                        <span
                            class="mt-1 block text-xs text-muted-foreground"
                            data-testid="workspace-execution-host-status"
                            >{{ hostCardStatus() }}</span
                        >
                    </button>

                    <button
                        type="button"
                        data-testid="workspace-execution-mode-docker"
                        class="rounded-md border p-3 text-left opacity-60"
                        disabled
                    >
                        <span class="block text-sm font-semibold">{{
                            t("workspace.executionModeDocker")
                        }}</span>
                        <span class="mt-1 block text-xs text-muted-foreground">{{
                            t("workspace.dockerPostponed")
                        }}</span>
                    </button>
                </section>

                <section class="grid gap-4" data-testid="workspace-config-identity">
                    <div class="grid gap-2">
                        <label class="text-sm font-medium" for="ws-create-name">{{
                            t("workspace.nameLabel")
                        }}</label>
                        <Input
                            id="ws-create-name"
                            v-model="name"
                            data-testid="workspace-create-name"
                            data-form-field="workspaceForm.name"
                            :placeholder="t('workspace.namePlaceholder')"
                            maxlength="120"
                            @update:model-value="nameTouched = true"
                        />
                        <p
                            v-if="nameValidation.showError"
                            class="text-xs text-destructive"
                            data-testid="workspace-name-error"
                        >
                            {{ t(nameValidation.primaryIssue!.messageKey) }}
                        </p>
                    </div>
                    <div class="grid gap-2">
                        <label class="text-sm font-medium" for="ws-create-description">{{
                            t("workspace.descriptionLabel")
                        }}</label>
                        <Input
                            id="ws-create-description"
                            v-model="description"
                            data-form-field="workspaceForm.description"
                            :placeholder="t('workspace.descriptionPlaceholder')"
                            maxlength="500"
                            @update:model-value="descriptionTouched = true"
                        />
                        <p
                            v-if="descriptionValidation.showError"
                            class="text-xs text-destructive"
                            data-testid="workspace-description-error"
                        >
                            {{ t(descriptionValidation.primaryIssue!.messageKey) }}
                        </p>
                    </div>
                </section>

                <dl
                    data-testid="workspace-create-summary"
                    class="grid gap-2 rounded-md border p-3 text-xs"
                >
                    <div class="flex justify-between gap-3">
                        <dt class="text-muted-foreground">
                            {{ t("workspace.summaryStorageMode") }}
                        </dt>
                        <dd>{{ storageModeLabel }}</dd>
                    </div>
                    <div v-if="isDirectAttach" class="flex items-start justify-between gap-3">
                        <dt class="shrink-0 text-muted-foreground">
                            {{ t("workspace.summaryDirectory") }}
                        </dt>
                        <dd
                            class="break-all text-right font-mono"
                            data-testid="workspace-summary-roots"
                        >
                            {{ validRootPaths.join(" · ") }}
                        </dd>
                    </div>
                    <div class="flex justify-between gap-3">
                        <dt class="text-muted-foreground">
                            {{ t("workspace.summaryExecutionMode") }}
                        </dt>
                        <dd data-testid="workspace-summary-execution-mode">
                            {{ executionModeLabel }}
                        </dd>
                    </div>
                    <template v-if="capabilityDetected">
                        <div class="flex justify-between gap-3">
                            <dt class="text-muted-foreground">
                                {{ t("workspace.summaryMaturity") }}
                            </dt>
                            <dd data-testid="workspace-summary-maturity">
                                {{ executionMaturity }}
                            </dd>
                        </div>
                        <div class="flex items-start justify-between gap-3">
                            <dt class="shrink-0 text-muted-foreground">
                                {{ t("workspace.summaryAvailability") }}
                            </dt>
                            <dd
                                data-testid="workspace-summary-availability"
                                :class="
                                    isDirectAttach && !activePreflight?.available
                                        ? 'text-destructive'
                                        : ''
                                "
                            >
                                {{ executionAvailability }}
                            </dd>
                        </div>
                    </template>
                    <p
                        v-else
                        class="text-muted-foreground"
                        data-testid="workspace-summary-capability-pending"
                    >
                        {{ capabilitySummaryHint }}
                    </p>
                </dl>

                <div
                    v-if="executionMode === 'windows-host'"
                    class="rounded-md border border-amber-500/40 bg-amber-50/60 p-3 dark:bg-amber-950/30"
                >
                    <p class="text-xs font-medium">{{ t("workspace.hostRiskTitle") }}</p>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ t("workspace.hostRiskDescription") }}
                    </p>
                    <label class="mt-2 flex items-start gap-2 text-xs">
                        <Checkbox
                            data-testid="workspace-host-risk-ack"
                            :model-value="hostRiskAck"
                            @update:model-value="hostRiskAck = $event === true"
                        />
                        <span>{{ t("workspace.hostRiskAckLabel") }}</span>
                    </label>
                    <p v-if="!hostRiskAck" class="mt-1 text-xs text-destructive">
                        {{ t("workspace.hostRiskAckRequired") }}
                    </p>
                </div>

                <p
                    v-if="submitError"
                    class="text-sm text-destructive"
                    data-testid="workspace-create-error"
                >
                    {{ submitError }}
                </p>
            </div>

            <DialogFooter class="flex-wrap sm:items-center">
                <!-- task-1019 / task-1126：禁用原因必须与按钮同处 footer，且在 1366×768 首屏可见。 -->
                <p
                    v-if="!canSubmit && submitBlockReason"
                    id="workspace-create-submit-blocked"
                    class="text-xs text-muted-foreground sm:mr-auto"
                    data-testid="workspace-submit-blocked"
                    aria-live="polite"
                >
                    {{ submitBlockReason }}
                </p>
                <Button variant="ghost" @click="emit('close')">{{ t("workspace.cancel") }}</Button>
                <Button
                    type="button"
                    data-testid="workspace-create-submit"
                    :disabled="!canSubmit"
                    :aria-describedby="
                        !canSubmit && submitBlockReason
                            ? 'workspace-create-submit-blocked'
                            : undefined
                    "
                    @click="handleCreate"
                >
                    <LoaderCircle v-if="saving" class="animate-spin" aria-hidden="true" />
                    {{ t("workspace.create") }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>

    <DirectoryPickerDialog
        :open="pickerOpen"
        :initial-path="roots[roots.length - 1]?.path ?? ''"
        @close="pickerOpen = false"
        @select="onDirectorySelected"
    />
</template>
