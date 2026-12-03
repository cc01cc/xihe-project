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
import { FolderOpen, ShieldAlert, X } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";

/** task-957：单页配置；R48 打开即列目录，目录由 Runtime 解析。 */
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

// PLAN-0612 M4.3 / task-1572：托管副本冻结，删说明块（D-1953）。
const storageMode = ref<WorkspaceStorageMode>("direct_attach");
const executionMode = ref<WorkspaceDirectAttachExecutionMode>("windows-mxc"),
    name = ref(""),
    description = ref("");
const saving = ref(false),
    submitError = ref(""),
    idempotencyKey = ref<string | null>(null);

// R45/R49：多根按位置存；task-1442 目录只从独立 picker 进入。
const roots = ref<RootDraft[]>([]);
const pickerOpen = ref(false);

// task-1572：preflight 失败按根目录分开存，归属到具体那一行。
const preflightLoading = ref(false);
const preflightByPath = ref<Record<string, string>>({});
const mxcPreflight = ref<WorkspaceCapabilityPreflight | null>(null);
const hostPreflight = ref<WorkspaceCapabilityPreflight | null>(null);

// task-992: product-managed MXC install (state/version/size + one-click install).
const mxcInstall = ref<MxcInstallSnapshot | null>(null);
const mxcInstallLoading = ref(false);
const mxcInstalling = ref(false);
const mxcInstallError = ref("");

const hostRiskAck = ref(false);
const hostRiskAckTouched = ref(false);
const nameTouched = ref(false),
    descriptionTouched = ref(false),
    rootsTouched = ref(false);

/** task-1572 批注 5：用户未做任何输入时页脚不出现汇总；任一处交互即解锁。 */
const formInteracted = computed(
    () =>
        nameTouched.value ||
        descriptionTouched.value ||
        rootsTouched.value ||
        hostRiskAckTouched.value,
);

const isDirectAttach = computed(() => storageMode.value === "direct_attach");

/** task-1572 批注 4：目录从属所选后端（现有两后端均需目录，恒 true；非 Docker 双活预埋）。 */
const selectedBackendNeedsDirectory = computed(() => isDirectAttach.value);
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
    () => rootValidations.value.find((v) => v.showError)?.primaryIssue ?? null,
);

/** task-1572：某根目录探测失败原因。 */
const rootPreflightError = (hostPath: string): string =>
    preflightByPath.value[hostPath.trim()] ?? "";

const anyRootPreflightError = computed(
    () => roots.value.map((root) => rootPreflightError(root.path)).find(Boolean) ?? "",
);

/** task-1019：按钮禁用时必须说清第一条阻塞原因（字段错误本身走行内 error）。 */
const submitBlockReason = computed(() => {
    if (saving.value) return t("workspace.submitBlockedSaving");
    // task-1572 批注 5：名称/描述的错误只走输入框旁的行内 error，页脚不再复述。
    if (isDirectAttach.value) {
        if (anyRootPreflightError.value) {
            const index = roots.value.findIndex((root) => rootPreflightError(root.path)) + 1;
            return t("workspace.submitBlockedInvalidRoot", {
                index,
                reason: anyRootPreflightError.value,
            });
        }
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
        if (!executionSelectionValid.value)
            return t("workspace.submitBlockedBackend", { mode: executionModeLabel.value });
    }
    if (executionMode.value === "windows-host" && !hostRiskAck.value)
        return t("workspace.hostRiskAckRequired");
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

/** task-1442：目录已选且 preflight 有结果才算检测完成，pending 不渲染成故障态。 */
const capabilityDetected = computed(
    () => !isDirectAttach.value || (hasRootPath.value && activePreflight.value !== null),
);

const capabilitySummaryHint = computed(() => {
    if (!hasRootPath.value) return t("workspace.capabilityPendingHint");
    if (preflightLoading.value) return t("workspace.preflightChecking");
    if (anyRootPreflightError.value) return anyRootPreflightError.value;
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
    storageMode.value = "direct_attach";
    executionMode.value = "windows-mxc";
    name.value = "";
    description.value = "";
    saving.value = false;
    submitError.value = "";
    idempotencyKey.value = null;
    roots.value = [];
    pickerOpen.value = false;
    preflightLoading.value = false;
    preflightByPath.value = {};
    mxcPreflight.value = null;
    hostPreflight.value = null;
    hostRiskAck.value = false;
    hostRiskAckTouched.value = false;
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
        preflightByPath.value = {};
        return;
    }
    preflightLoading.value = true;
    preflightByPath.value = {};
    mxcPreflight.value = null;
    hostPreflight.value = null;
    try {
        // task-1572：逐根落结果，失败 cause 留在自己那一行；聚合只用于后端卡/摘要。
        const settled = await Promise.allSettled(
            paths.map(async (hostPath) => {
                const modes = ["windows-mxc", "windows-host"] as const;
                const [mxc, host] = await Promise.allSettled(
                    modes.map((mode) =>
                        api.preflightDirectAttach({ hostPath, executionMode: mode }),
                    ),
                );
                return { hostPath, mxc, host };
            }),
        );
        const mxcList: WorkspaceCapabilityPreflight[] = [],
            hostList: WorkspaceCapabilityPreflight[] = [];
        const byPath: Record<string, string> = {};
        for (const result of settled) {
            if (result.status === "rejected") {
                logger.error("Workspace capability preflight failed", result.reason);
                continue;
            }
            const { hostPath, mxc, host } = result.value;
            if (mxc.status === "fulfilled") mxcList.push(mxc.value);
            if (host.status === "fulfilled") hostList.push(host.value);
            const cause =
                mxc.status === "rejected"
                    ? mxc.reason
                    : host.status === "rejected"
                      ? host.reason
                      : null;
            if (cause) logger.error("Workspace capability preflight failed", cause);
            byPath[hostPath] = cause ? preflightReason(cause) : "";
        }
        preflightByPath.value = byPath;
        // task-1572：任一目录失败则后端汇总保持未知态，避免摘要与行内错误自相矛盾。
        const hasFailedRoot = Object.values(byPath).some(Boolean);
        mxcPreflight.value = hasFailedRoot ? null : aggregatePreflights(mxcList);
        hostPreflight.value = hasFailedRoot ? null : aggregatePreflights(hostList);
        // task-1019：不再在每次 preflight 后强制切回 MXC。默认值在 reset() 里给，
        // 用户显式选过的后端必须保留；「不自动回退到宿主」的约束只针对**自动**切换，
        // 这里唯一允许的调整是：当前选中的后端不可用而另一个可用（见 picker 选择后的 preflight）。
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

/** task-1572：两卡状态文案同形，合并一份；差异只在传入的 preflight。 */
function cardStatus(preflight: WorkspaceCapabilityPreflight | null): string {
    if (!isDirectAttach.value) return t("workspace.managedExecutionUnknown");
    if (preflightLoading.value) return t("workspace.preflightChecking");
    if (!hasRootPath.value) return t("workspace.capabilityPendingHint");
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
                <!-- task-1572 ②：名称/描述是第一屏必须先给的身份，排在选择动作之前。 -->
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
                            :aria-invalid="nameValidation.showError ? true : undefined"
                            :aria-describedby="
                                nameValidation.showError ? 'workspace-name-error' : undefined
                            "
                            maxlength="120"
                            @update:model-value="nameTouched = true"
                        />
                        <p
                            v-if="nameValidation.showError"
                            id="workspace-name-error"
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
                            :aria-invalid="descriptionValidation.showError ? true : undefined"
                            :aria-describedby="
                                descriptionValidation.showError
                                    ? 'workspace-description-error'
                                    : undefined
                            "
                            maxlength="500"
                            @update:model-value="descriptionTouched = true"
                        />
                        <p
                            v-if="descriptionValidation.showError"
                            id="workspace-description-error"
                            class="text-xs text-destructive"
                            data-testid="workspace-description-error"
                        >
                            {{ t(descriptionValidation.primaryIssue!.messageKey) }}
                        </p>
                    </div>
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
                            >{{ cardStatus(mxcPreflight) }}</span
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
                            >{{ cardStatus(hostPreflight) }}</span
                        >
                    </button>

                    <!-- task-1572 ②：无隔离确认语义上属于「宿主执行」这个后端，紧跟其后。 -->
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
                                @update:model-value="
                                    hostRiskAckTouched = true;
                                    hostRiskAck = $event === true;
                                "
                            />
                            <span>{{ t("workspace.hostRiskAckLabel") }}</span>
                        </label>
                        <p
                            v-if="hostRiskAckTouched && !hostRiskAck"
                            class="mt-1 text-xs text-destructive"
                        >
                            {{ t("workspace.hostRiskAckRequired") }}
                        </p>
                    </div>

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

                <!-- task-1572 批注 4：目录是所选执行后端的存储参数，从属并后置于执行后端。 -->
                <section
                    v-if="selectedBackendNeedsDirectory"
                    class="grid gap-2"
                    data-testid="workspace-roots"
                >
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
                        data-testid="workspace-storage-single-option"
                        class="text-xs text-muted-foreground"
                    >
                        {{ t("workspace.directAttachDesc") }}
                    </p>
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
                            class="grid gap-1 rounded-md border p-1.5"
                        >
                            <div class="flex items-center gap-2">
                                <span
                                    class="w-5 shrink-0 text-center text-xs text-muted-foreground"
                                    >{{ index + 1 }}</span
                                >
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
                            <p
                                v-if="rootPreflightError(root.path)"
                                :id="`workspace-root-error-${root.id}`"
                                class="pl-7 text-xs text-destructive"
                                data-testid="workspace-root-preflight-error"
                            >
                                {{ rootPreflightError(root.path) }}
                            </p>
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

                <p
                    v-if="submitError"
                    class="text-sm text-destructive"
                    data-testid="workspace-create-error"
                >
                    {{ submitError }}
                </p>
            </div>

            <DialogFooter class="flex-wrap sm:items-center">
                <!-- task-1019 / task-1126：禁用原因必须与按钮同处 footer，且在 1366×768 首屏可见。
                     task-1572 批注 5：用户尚未交互时页脚不出现任何汇总；字段错误只走行内 error。 -->
                <p
                    v-if="formInteracted && !canSubmit && submitBlockReason"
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
                        formInteracted && !canSubmit && submitBlockReason
                            ? 'workspace-create-submit-blocked'
                            : undefined
                    "
                    @click="handleCreate"
                >
                    <LoaderCircle v-if="saving" aria-hidden="true" />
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
