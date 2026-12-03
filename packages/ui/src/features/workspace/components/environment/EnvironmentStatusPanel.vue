<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { CircleCheck, CircleHelp, CircleX, LoaderCircle, TriangleAlert } from "@lucide/vue";
import { computed } from "vue";
import { Button } from "../../../../components/ui/button";
// task-31：确认层用 vendor AlertDialog（与同页「删除工作区」、成员移除、任务移除同族）。
import AlertDialog from "../../../../components/ui/alert-dialog/AlertDialog.vue";
import AlertDialogCancel from "../../../../components/ui/alert-dialog/AlertDialogCancel.vue";
import AlertDialogContent from "../../../../components/ui/alert-dialog/AlertDialogContent.vue";
import AlertDialogDescription from "../../../../components/ui/alert-dialog/AlertDialogDescription.vue";
import AlertDialogFooter from "../../../../components/ui/alert-dialog/AlertDialogFooter.vue";
import AlertDialogHeader from "../../../../components/ui/alert-dialog/AlertDialogHeader.vue";
import AlertDialogTitle from "../../../../components/ui/alert-dialog/AlertDialogTitle.vue";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../../components/ui/collapsible";
import { useEnvironmentLabels } from "../../composables/useEnvironmentLabels";
import { statusMetaFor } from "../../lib/environmentLabels";
import type { WorkspaceEnvironment } from "../../../../types";

/**
 * EnvironmentStatusPanel — 环境页的状态区：后端冻结横幅、状态徽标与恢复提示、
 * 准备 / 释放两张动作卡，以及释放确认弹窗。
 *
 * <p>task-1069 从 `pages/WorkspaceEnvironmentView.vue` 的 686–862 行**逐字搬移**：
 * 模板结构、判定顺序、`data-testid`、注释全部未改。父级响应式状态换成显式 props、
 * 两个动作换成 emit —— 取数与请求仍在父视图，本组件只是它的渲染分段。</p>
 *
 * <p>`releaseConfirmOpen` 走 `defineModel` 而不是 prop：释放成功后父视图要把它关掉
 * （原 `handleRelease` 里的 `releaseConfirmOpen.value = false`），而开合状态由本段模板
 * 的按钮写。双向绑定是能同时满足这两点的唯一形态，且不引入第二个状态源。</p>
 */
const props = defineProps<{
    /** 父视图 `v-else-if="environment"` 之后才渲染，必非 null。 */
    environment: WorkspaceEnvironment;
    executionBackendFrozen: boolean;
    showPrepare: boolean;
    preparing: boolean;
    prepareError: string;
    showRelease: boolean;
    activeJobCount: number;
    releasing: boolean;
    releaseError: string;
}>();

const emit = defineEmits<{ prepare: []; release: [] }>();
const releaseConfirmOpen = defineModel<boolean>("releaseConfirmOpen", {
    required: true,
});

const { t } = useI18n();
const { statusLabel, executionModeLabel } = useEnvironmentLabels();

const summaryVisuals = {
    ready: {
        cls: "border-emerald-500/50 bg-emerald-500/5 text-emerald-800 dark:text-emerald-200",
        icon: CircleCheck,
    },
    degraded: {
        cls: "border-amber-500/50 bg-amber-500/5 text-amber-800 dark:text-amber-200",
        icon: TriangleAlert,
    },
    unavailable: {
        cls: "border-red-500/50 bg-red-500/5 text-red-800 dark:text-red-200",
        icon: CircleX,
    },
    unknown: {
        cls: "border-slate-400/50 bg-muted/40 text-foreground",
        icon: CircleHelp,
    },
} as const;

const environmentSummary = computed(() => {
    const status = String(props.environment.status ?? "")
        .trim()
        .toLowerCase();
    const runtimeStatus = String(props.environment.runtime?.status ?? "")
        .trim()
        .toLowerCase();
    const knownStatuses = new Set([
        "ready",
        "materializing",
        "paused",
        "stopped",
        "destroying",
        "degraded",
        "blocked",
        "stale",
        "unbound",
        "pending",
    ]);
    const unavailableStatuses = new Set(["blocked", "destroying"]);
    const healthyRuntimeStatuses = new Set([
        "ready",
        "up",
    ]);
    const degradedStatuses = new Set([
        "materializing",
        "paused",
        "stopped",
        "degraded",
        "stale",
        "unbound",
        "pending",
    ]);

    if (!knownStatuses.has(status)) {
        return { state: "unknown" as const, status: "unknown" };
    }
    if (unavailableStatuses.has(status)) {
        return { state: "unavailable" as const, status };
    }
    if (runtimeStatus === "blocked" || runtimeStatus === "destroying") {
        return { state: "unavailable" as const, status: runtimeStatus };
    }
    if (runtimeStatus === "unavailable") {
        return { state: "unavailable" as const, status: "blocked" };
    }
    if (
        degradedStatuses.has(status) ||
        (runtimeStatus.length > 0 && !healthyRuntimeStatuses.has(runtimeStatus)) ||
        props.environment.capability?.available === false ||
        props.environment.jobCapability?.available === false
    ) {
        return {
            state: "degraded" as const,
            status: degradedStatuses.has(status) ? status : "degraded",
        };
    }
    return { state: "ready" as const, status: "ready" };
});
const summaryVisual = computed(() => summaryVisuals[environmentSummary.value.state]);
const statusMeta = computed(() => statusMetaFor(environmentSummary.value.status));

/**
 * 模板仍写 `handlePrepare` / `handleRelease`（逐字搬移，不改一个字符）——
 * 这里只是把两个动作转成 emit，实际请求与状态回滚都在父视图。
 */
function handlePrepare(): void {
    emit("prepare");
}

function handleRelease(): void {
    emit("release");
}
</script>

<template>
    <!-- PLAN-0612 M4.3 / 2026-10-31 裁定: an existing workspace on the Docker execution
                     backend must say up front that the backend is frozen and point at direct_attach,
                     instead of failing later at container creation. -->
    <div
        v-if="executionBackendFrozen"
        class="rounded-lg border border-amber-500/40 bg-amber-500/10 p-4 text-sm"
        data-testid="workspace-execution-backend-frozen"
    >
        <p class="font-medium">{{ t("workspace.executionBackendFrozenTitle") }}</p>
        <p class="mt-1 text-xs text-muted-foreground">
            {{ t("workspace.executionBackendFrozenHint") }}
        </p>
    </div>
    <section
        class="rounded-xl border-l-4 border p-5 shadow-sm"
        :class="summaryVisual.cls"
        data-testid="workspace-environment-summary"
        :data-state="environmentSummary.state"
        aria-live="polite"
    >
        <div class="flex flex-wrap items-start justify-between gap-x-8 gap-y-4">
            <div class="flex min-w-0 items-start gap-3">
                <component
                    :is="summaryVisual.icon"
                    class="mt-1 size-6 shrink-0"
                    aria-hidden="true"
                />
                <div class="min-w-0">
                    <p class="text-xs font-medium uppercase tracking-wide opacity-75">
                        {{ t("workspace.environmentFieldStatus") }}
                    </p>
                    <p
                        class="mt-1 text-xl font-semibold tracking-tight"
                        data-testid="workspace-environment-status"
                        data-summary-testid="workspace-environment-summary-status"
                        :title="environment.status"
                        :data-value="environment.status"
                        :data-summary-status="environmentSummary.status"
                    >
                        {{ statusLabel(environmentSummary.status) }}
                    </p>
                    <p
                        v-if="environmentSummary.state !== 'ready'"
                        class="mt-1 max-w-2xl text-sm opacity-90"
                        data-testid="workspace-environment-recovery"
                        data-summary-testid="workspace-environment-summary-hint"
                    >
                        {{ t(statusMeta.recoveryKey) }}
                    </p>
                </div>
            </div>
            <div class="min-w-48 sm:text-right">
                <p class="text-xs font-medium opacity-75">
                    {{ t("workspace.environmentFieldExecutionMode") }}
                </p>
                <p
                    class="mt-1 text-base font-semibold"
                    data-testid="workspace-environment-execution-mode"
                >
                    {{ executionModeLabel(environment.executionMode) }}
                </p>
            </div>
        </div>
        <Collapsible class="mt-3">
            <CollapsibleTrigger as-child>
                <button
                    type="button"
                    class="text-xs underline underline-offset-2 opacity-75 hover:opacity-100"
                    data-testid="workspace-environment-technical-toggle"
                >
                    {{ t("errors.technicalDetail") }}
                </button>
            </CollapsibleTrigger>
            <CollapsibleContent>
                <p class="mt-2 text-xs opacity-75">
                    {{ t("workspace.environmentWorkspaceId") }}
                </p>
                <p
                    class="mt-1 break-all font-mono text-xs"
                    data-testid="workspace-environment-technical-id"
                >
                    {{ environment.workspaceId }}
                </p>
            </CollapsibleContent>
        </Collapsible>
    </section>

    <div
        v-if="showPrepare"
        class="flex flex-wrap items-center justify-between gap-4 rounded-lg border border-sky-500/40 bg-sky-50 dark:bg-sky-950 p-5"
        data-testid="workspace-prepare-card"
    >
        <div>
            <p class="text-sm font-medium">
                {{ t("workspace.environmentUnmaterializedTitle") }}
            </p>
            <p class="mt-1 max-w-xl text-xs text-muted-foreground">
                {{ t("workspace.environmentUnmaterializedHint") }}
            </p>
            <p v-if="prepareError" class="mt-2 text-xs text-destructive">
                {{ prepareError }}
            </p>
        </div>
        <button
            class="px-4 py-2 text-sm rounded bg-primary text-primary-foreground hover:opacity-90 disabled:opacity-50"
            :disabled="preparing"
            data-testid="workspace-prepare-button"
            @click="handlePrepare"
        >
            <LoaderCircle
                v-if="preparing"
                class="mr-1 inline-block size-3 animate-spin"
                aria-hidden="true"
            />
            {{
                preparing
                    ? t("workspace.environmentPreparePreparing")
                    : t("workspace.environmentPrepare")
            }}
        </button>
    </div>

    <div
        v-if="showRelease"
        class="flex flex-wrap items-center justify-between gap-4 rounded-lg border p-5"
        data-testid="workspace-release-card"
    >
        <div>
            <p class="text-sm font-medium">{{ t("workspace.releaseTitle") }}</p>
            <p class="mt-1 max-w-xl text-xs text-muted-foreground">
                {{ t("workspace.releaseHint") }}
            </p>
            <p
                v-if="activeJobCount > 0"
                class="mt-2 text-xs text-destructive"
                data-testid="workspace-runtime-release-status"
            >
                {{ t("workspace.releaseBusyHint", { count: activeJobCount }) }}
            </p>
            <p
                v-else-if="releaseError"
                class="mt-2 text-xs text-destructive"
                data-testid="workspace-runtime-release-status"
            >
                {{ releaseError }}
            </p>
        </div>
        <!--
                        task-53 item 3：本动作是**低频且可逆**的（只回收 watcher / 内存 / Job 进程树，
                        不删文件，下次使用自动重建），原先却用 `border-destructive/60 text-destructive`
                        —— 那是「危险且难以撤销」的视觉语言。按既有裁定 PLAN-0631 反馈②「低频可逆不配
                        主按钮层级」，改为中性 ghost：红色留给真正不可逆的动作（本页的「删除工作区」）。
                        判据不是「红色不好看」，而是**注意力预算**（DEV-011 §10）：会误操作才值得上色。
                    -->
        <button
            class="px-4 py-2 text-sm rounded border border-border text-foreground hover:bg-muted disabled:opacity-50"
            :disabled="releasing || activeJobCount > 0"
            data-testid="workspace-runtime-release"
            @click="releaseConfirmOpen = true"
        >
            <LoaderCircle
                v-if="releasing"
                class="mr-1 inline-block size-3 animate-spin"
                aria-hidden="true"
            />
            {{ releasing ? t("workspace.releaseReleasing") : t("workspace.releaseAction") }}
        </button>
    </div>

    <!--
                    task-31（ui-2 自审 batch-1 A/B 维，读数 `readings/verify4.json releaseOverlay`）：
                    改前这里是**自绘遮罩**（`div` + `fixed inset-0 bg-black/40`），实测
                    `role=null` / `aria-modal=null` / `focusInside=false` / `escClosed=false`；
                    而同页「删除工作区」用的是 vendor `AlertDialog`（role / Esc / 焦点都正常）
                    ⇒ 同一页两套确认交互。按「控件优先用栈内 UI 库」换成 `AlertDialog`
                    （与成员移除、自动化任务移除同一个原语）。

                    两条实现要点：
                    ① 确认按钮是**普通 `Button`**，不是 `AlertDialogAction` —— 后者点击后
                       无条件关窗（reka 的 DialogClose 包装），而本动作有副作用、还要在框内
                       显示 `releasing` 与 `releaseError` ⇒ 顺序必须是「先取 payload → 请求 →
                       成功才关」（packages/ui/AGENTS.md §Reka UI 交互陷阱 / task-312）。
                    ② `aria-modal="true"` 由我们显式给：reka-ui 的 `AlertDialogContent`
                       **不产**这个属性（`dist/Dialog/DialogContentImpl.js` 只设
                       aria-labelledby/describedby），而本仓既有弹窗一律显式补
                       （BaseModal / AttachmentPreviewDialog / ResourcesLayout / SessionList）。
                -->
    <AlertDialog
        :open="releaseConfirmOpen"
        @update:open="(value: boolean) => (releaseConfirmOpen = value)"
    >
        <AlertDialogContent data-testid="workspace-release-confirm" aria-modal="true">
            <AlertDialogHeader>
                <AlertDialogTitle>{{ t("workspace.releaseConfirmTitle") }}</AlertDialogTitle>
                <AlertDialogDescription>
                    {{ t("workspace.releaseConfirmBody") }}
                </AlertDialogDescription>
            </AlertDialogHeader>
            <p v-if="releaseError" class="text-sm text-destructive">
                {{ releaseError }}
            </p>
            <AlertDialogFooter>
                <AlertDialogCancel data-testid="workspace-release-cancel">
                    {{ t("workspace.cancel") }}
                </AlertDialogCancel>
                <Button
                    variant="destructive"
                    :disabled="releasing"
                    data-testid="workspace-release-confirm-button"
                    @click="() => void handleRelease()"
                >
                    {{ t("workspace.releaseConfirmAction") }}
                </Button>
            </AlertDialogFooter>
        </AlertDialogContent>
    </AlertDialog>
</template>
