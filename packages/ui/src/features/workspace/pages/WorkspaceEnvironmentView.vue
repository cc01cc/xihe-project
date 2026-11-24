<script setup lang="ts">
import { computed, onMounted, ref, watch, onBeforeUnmount, nextTick } from "vue";
import { useRoute } from "vue-router";
import { useI18n } from "vue-i18n";
import { api, ApiError, isExecutionModeSwitchProbeFailure } from "../../../composables/api";
import { useAuthStore } from "../../../stores/auth";
import { discloseHostPath, type HostPathPrincipal } from "../lib/hostPathDisclosure";
import { logger } from "../../../lib/logger";
import { causeErrorToastText } from "../../../lib/errorMessages";
import { toast } from "vue-sonner";
import { RefreshCw } from "@lucide/vue";
import { useEnvironmentLabels } from "../composables/useEnvironmentLabels";
import { DIRECT_ATTACH_EXECUTION_MODES } from "../lib/environmentLabels";
import EnvironmentStatusPanel from "../components/environment/EnvironmentStatusPanel.vue";
import EnvironmentStorageCard from "../components/environment/EnvironmentStorageCard.vue";
import EnvironmentExecutionCard from "../components/environment/EnvironmentExecutionCard.vue";
import EnvironmentRuntimeCard from "../components/environment/EnvironmentRuntimeCard.vue";
import EnvironmentJobsPanel from "../components/environment/EnvironmentJobsPanel.vue";
import type { WorkspaceJob } from "../../../types";

type Environment = Awaited<ReturnType<typeof api.getWorkspaceEnvironment>>;

/**
 * 工作区环境页（task-1069 拆分后）。
 *
 * <p>**本页现在只负责三件事**：取数与轮询、写动作（准备 / 释放 / 换执行模式）、
 * 以及把这些状态分派给 `components/environment/` 下的五段视图。枚举 → 人话的映射
 * 收敛在 `lib/environmentLabels.ts`（原样搬移，判定未改）。</p>
 *
 * <p>拆分是**纯搬运**：模板区间、判定顺序、`data-testid` 与注释逐字保留，
 * 行为零变化。原先写在「本文件」层面的判据出处（PLAN-0345 / 0391 / 0396 / 0551 /
 * 0612 M4.3 / task-31 / 46 / 49 / 51 / 53 / 57 / 59 / 79 / 91 / 1026）随各自代码
 * 一起落到了对应的子组件与 lib 文件里。</p>
 */
const route = useRoute(),
    auth = useAuthStore(),
    { t } = useI18n(),
    environment = ref<Environment | null>(null),
    jobs = ref<WorkspaceJob[]>([]),
    loading = ref(false),
    error = ref(""),
    preparing = ref(false),
    prepareError = ref(""),
    selectedExecutionMode = ref<"docker" | "windows-mxc" | "windows-host">("docker"),
    changingExecutionMode = ref(false),
    pollTimer = ref<ReturnType<typeof setInterval> | null>(null),
    workspaceId = computed(() => {
        const fromRoute = String(route.params.workspaceId ?? "").trim();
        return fromRoute || auth.currentWorkspaceId || "";
    });

const { executionModeLabel, storageBackendLabel, storageModeLabel } = useEnvironmentLabels();

const showPrepare = computed(() => {
    const s = (environment.value?.status ?? "").toLowerCase();
    return s === "unbound" || s === "pending" || s === "blocked";
});

// PLAN-0391: release is offered while the runtime holds resources.
const releasing = ref(false),
    releaseError = ref(""),
    releaseConfirmOpen = ref(false),
    showRelease = computed(() => {
        const s = (environment.value?.status ?? "").toLowerCase();
        return s === "ready" || s === "paused" || s === "stopped";
    }),
    activeJobCount = computed(() => environment.value?.runtime?.activeJobCount ?? 0);

function newIdempotencyKey(): string {
    const random = globalThis.crypto?.randomUUID?.();
    return random ?? `release-${Date.now()}-${Math.random().toString(36).slice(2)}`;
}

async function handleRelease() {
    const id = workspaceId.value;
    if (!id || releasing.value) return;
    releasing.value = true;
    releaseError.value = "";
    // Flip the button state before the first await (mock/E2E timing).
    await nextTick();
    try {
        await api.releaseWorkspaceRuntime(id, newIdempotencyKey());
        releaseConfirmOpen.value = false;
        toast.success(t("workspace.releaseSuccess"));
        await loadEnvironment();
    } catch (cause) {
        const code = cause instanceof ApiError ? cause.problem.code : null;
        logger.error("Release workspace runtime failed", cause);
        releaseError.value =
            code === "WORKSPACE_BUSY"
                ? t("workspace.releaseBusyError")
                : cause instanceof ApiError
                  ? cause.message
                  : t("workspace.releaseFailed");
        toast.error(releaseError.value);
    } finally {
        releasing.value = false;
    }
}

// PLAN-0396：Job 可用性来自 Runtime capabilities（CP 透出），不再与
// `executionMode === 'docker'` 绑定；不可用/未知时给显式原因并禁用入口。
const jobCapability = computed(() => environment.value?.jobCapability),
    jobStartAvailable = computed(
        () => Boolean(jobCapability.value?.canStart) && jobCapability.value?.available === true,
    );
const jobStartReason = computed(() => {
    const capability = jobCapability.value;
    if (!capability) return t("workspace.environmentJobCapabilityUnknown");
    if (!jobStartAvailable.value) {
        return t("workspace.environmentJobCapabilityUnavailable", {
            reason:
                capability.unavailableReason ??
                t("workspace.environmentJobCapabilityReasonMissing"),
        });
    }
    // task-59：提示语里的后端名也不能是 wire 值（原来可能直接拼出 "windows-mxc"）。
    const rawBackend = capability.backendKind || environment.value?.executionMode || "";
    const backend = rawBackend
        ? executionModeLabel(rawBackend)
        : t("workspace.environmentBackendUnknown");
    if (capability.canIsolateFilesystem === true) {
        return t("workspace.environmentJobCapabilitySandboxed", { backend });
    }
    if (capability.canIsolateFilesystem === false) {
        return t("workspace.environmentJobCapabilityUnrestricted", { backend });
    }
    return t("workspace.environmentJobCapabilityUnknownIsolation", { backend });
});

// `hostPath` is a privileged projection. A null/safe projection must never be
// replaced with a locally cached path, and a raw path is only shown to an
// instance admin or the workspace owner. The rule itself lives in
// `lib/hostPathDisclosure` so the workspace settings page ("物理目录" row) reads
// exactly the same thing as this page — task-51 / batch-02.
const hostPathPrincipal = computed<HostPathPrincipal>(() => ({
    userId: auth.user?.id,
    isInstanceAdmin: auth.isAdmin,
    ownerId: auth.workspace?.ownerId,
}));
const disclosedHostPath = computed(() =>
    discloseHostPath(environment.value?.hostPath, hostPathPrincipal.value),
);

// PLAN-0551: managed_import is docker-only and direct_attach only switches between
// MXC and host. The page must never offer a combination CP rejects with 400.
const currentExecutionMode = computed(() => environment.value?.executionMode ?? "");
const isDirectAttachStorage = computed(() => environment.value?.storageMode === "direct_attach");
const managedExecutionModeIsDocker = computed(() => currentExecutionMode.value === "docker");
/**
 * PLAN-0612 M4.3: the workspace Docker execution backend is frozen (2026-10-31 ruling). Any
 * workspace still on it — either a `managed_import` workspace (docker-only) or a direct_attach one
 * that was switched to docker — gets the banner.
 */
const executionBackendFrozen = computed(
    () => managedExecutionModeIsDocker.value || environment.value?.storageMode === "managed_import",
);
const hasLegacyExecutionMode = computed(
    () =>
        isDirectAttachStorage.value &&
        !DIRECT_ATTACH_EXECUTION_MODES.includes(
            currentExecutionMode.value as (typeof DIRECT_ATTACH_EXECUTION_MODES)[number],
        ),
);
const managedExecutionModeLabel = computed(() => {
    if (managedExecutionModeIsDocker.value) return t("workspace.executionModeFixed");
    return t("workspace.executionModeLegacy");
});

const storageBackendText = computed(() =>
    storageBackendLabel(String(environment.value?.storageBackend ?? "")),
);
const storageModeText = computed(() =>
    storageModeLabel(String(environment.value?.storageMode ?? "")),
);
/**
 * managed_import 固定绑 Docker 执行后端，而该后端已冻结（PLAN-0618 完全冻结）
 * ⇒ 换词之外还要给一句「为什么不可用」，否则「托管副本」看起来像个正常选项。
 */
const storageModeFrozen = computed(() => environment.value?.storageMode === "managed_import");

async function loadEnvironment() {
    const id = workspaceId.value;
    if (!id) {
        error.value = "Workspace context is required";
        return;
    }
    loading.value = true;
    error.value = "";
    try {
        environment.value = await api.getWorkspaceEnvironment(id);
        selectedExecutionMode.value = environment.value.executionMode;
        try {
            jobs.value = await api.getWorkspaceJobs(id);
        } catch (cause) {
            jobs.value = [];
            logger.warn(
                "Workspace Job projection unavailable: " +
                    (cause instanceof Error ? cause.message : String(cause)),
            );
        }
    } catch (cause) {
        error.value = causeErrorToastText(t, cause, t("workspace.environmentLoadFailed"));
    } finally {
        loading.value = false;
    }
}

async function handleExecutionModeChange(value: string) {
    const id = workspaceId.value;
    if (!id || !environment.value) return;
    const nextMode = value as typeof selectedExecutionMode.value;
    if (nextMode === environment.value.executionMode) return;
    changingExecutionMode.value = true;
    try {
        await api.updateWorkspaceExecutionMode(id, nextMode);
        toast.success(t("workspace.executionModeUpdated"));
        await loadEnvironment();
    } catch (cause) {
        selectedExecutionMode.value = environment.value.executionMode;
        logger.error("Execution mode update failed", cause);
        const code = cause instanceof ApiError ? cause.problem.code : null;
        if (code === "WORKSPACE_BUSY") {
            // PLAN-0384 T2.4: an active Job blocks the switch; guide the user to stop it first.
            toast.error(t("workspace.executionModeBusy"));
        } else if (nextMode === "windows-mxc" && isExecutionModeSwitchProbeFailure(code)) {
            // MXC probe failure: offer an explicit switch to host; never fall back automatically.
            toast.error(t("workspace.executionModeMxcFailed"));
        } else {
            toast.error(causeErrorToastText(t, cause, t("workspace.executionModeUpdateFailed")));
        }
    } finally {
        changingExecutionMode.value = false;
    }
}

async function handlePrepare() {
    const id = workspaceId.value;
    if (!id || preparing.value) return;
    preparing.value = true;
    prepareError.value = "";
    // Set synchronously before the first await so the button state flips
    // even if the request resolves on the next microtask (mock/E2E timing).
    await nextTick();
    try {
        await api.materializeWorkspace(id);
        toast.success(t("workspace.environmentMaterializeStarted"));
        startPolling();
    } catch (cause) {
        logger.error("Prepare workspace failed", cause);
        prepareError.value = t("workspace.environmentMaterializeStartFailed");
        toast.error(
            causeErrorToastText(t, cause, t("workspace.environmentMaterializeStartFailed")),
        );
        preparing.value = false;
    }
}

function startPolling() {
    stopPolling();
    pollTimer.value = setInterval(async () => {
        const id = workspaceId.value;
        if (!id) {
            stopPolling();
            return;
        }
        try {
            environment.value = await api.getWorkspaceEnvironment(id);
            const s = (environment.value?.status ?? "").toLowerCase();
            if (s === "ready" || s === "blocked") {
                stopPolling();
                if (s === "ready") toast.success(t("workspace.environmentReady"));
            }
        } catch (cause) {
            logger.warn(
                "Environment poll failed: " +
                    (cause instanceof Error ? cause.message : String(cause)),
            );
        }
    }, 3000);
}

function stopPolling() {
    if (pollTimer.value) {
        clearInterval(pollTimer.value);
        pollTimer.value = null;
    }
    preparing.value = false;
}

onMounted(loadEnvironment);
watch(
    () => workspaceId.value,
    () => {
        stopPolling();
        loadEnvironment();
    },
);
onBeforeUnmount(stopPolling);
</script>

<template>
    <section class="min-h-full bg-background px-4 py-8 sm:px-8">
        <div class="mx-auto max-w-5xl">
            <header class="mb-8 border-b pb-5">
                <p class="text-xs font-medium tracking-widest text-muted-foreground">
                    {{ t("workspace.environmentEyebrow") }}
                </p>
                <h1
                    data-testid="workspace-environment-heading"
                    class="mt-2 text-2xl font-semibold tracking-tight"
                >
                    {{ t("workspace.environmentState") }}
                </h1>
                <p class="mt-2 max-w-2xl text-sm text-muted-foreground">
                    {{ t("workspace.environmentSubtitle") }}
                </p>
            </header>

            <div class="mb-5 flex justify-end">
                <button
                    class="px-3 py-1.5 text-xs rounded border hover:bg-accent text-muted-foreground transition-colors"
                    :title="t('common.refresh')"
                    data-testid="workspace-environment-refresh"
                    @click="loadEnvironment()"
                >
                    <RefreshCw class="mr-1 inline-block size-3.5" aria-hidden="true" />
                    {{ t("common.refresh") }}
                </button>
            </div>

            <div v-if="loading" class="rounded-lg border p-6 text-sm text-muted-foreground">
                {{ t("workspace.environmentLoading") }}
            </div>
            <div
                v-else-if="error"
                class="rounded-lg border border-destructive/40 p-6 text-sm text-destructive"
            >
                {{ error }}
            </div>
            <div v-else-if="environment" class="space-y-5">
                <EnvironmentStatusPanel
                    :environment="environment"
                    :execution-backend-frozen="executionBackendFrozen"
                    :show-prepare="showPrepare"
                    :preparing="preparing"
                    :prepare-error="prepareError"
                    :show-release="showRelease"
                    :active-job-count="activeJobCount"
                    :releasing="releasing"
                    :release-error="releaseError"
                    v-model:release-confirm-open="releaseConfirmOpen"
                    @prepare="handlePrepare"
                    @release="handleRelease"
                />

                <div class="grid gap-5 md:grid-cols-2">
                    <EnvironmentStorageCard
                        :environment="environment"
                        :disclosed-host-path="disclosedHostPath"
                        :storage-backend-text="storageBackendText"
                        :storage-mode-text="storageModeText"
                        :storage-mode-frozen="storageModeFrozen"
                    />
                    <EnvironmentExecutionCard
                        :environment="environment"
                        :selected-execution-mode="selectedExecutionMode"
                        :changing-execution-mode="changingExecutionMode"
                        :is-direct-attach-storage="isDirectAttachStorage"
                        :has-legacy-execution-mode="hasLegacyExecutionMode"
                        :current-execution-mode="currentExecutionMode"
                        :managed-execution-mode-label="managedExecutionModeLabel"
                        @change-execution-mode="handleExecutionModeChange"
                    />
                    <EnvironmentRuntimeCard :environment="environment" />
                    <EnvironmentJobsPanel
                        :jobs="jobs"
                        :job-start-available="jobStartAvailable"
                        :job-start-reason="jobStartReason"
                    />
                </div>
            </div>
        </div>
    </section>
</template>
