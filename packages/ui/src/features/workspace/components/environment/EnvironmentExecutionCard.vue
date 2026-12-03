<script setup lang="ts">
import { computed, ref } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { CircleCheck, CircleHelp, TriangleAlert } from "@lucide/vue";
import { logger } from "../../../../lib/logger";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../../components/ui/collapsible";
import { Button } from "../../../../components/ui/button";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";
import { useEnvironmentLabels } from "../../composables/useEnvironmentLabels";
import { DIRECT_ATTACH_EXECUTION_MODES } from "../../lib/environmentLabels";
import type { WorkspaceEnvironment } from "../../../../types";

/**
 * EnvironmentExecutionCard — 执行配置卡片：执行配置状态、执行模式选择、能力探测、
 * generation 与 spec digest 折叠区。
 *
 * <p>task-1069 从 `pages/WorkspaceEnvironmentView.vue` 的 913–1129 行逐字搬移。</p>
 *
 * <p>**`executionSpecSnapshot` / `specDigest` / `digestOpen` / `copySpecDigest` 落在这里**
 * 而不是继续从父视图传：实测原文件里只有这一段模板引用它们（父级无其它消费者），
 * 「算指纹 + 展示指纹 + 复制指纹」是同一职责，收在一处才是拆分而不是搬家。</p>
 *
 * <p>执行模式的**切换仍归父视图**（emit + `changingExecutionMode` 回传）：它要发请求、
 * 失败时要按 400/409 分流并回滚选中值（PLAN-0384 T2.4 / MXC 探活失败口径），
 * 那是数据层的事，不该搬进排版组件。</p>
 */
const props = defineProps<{
    environment: WorkspaceEnvironment;
    selectedExecutionMode: string;
    changingExecutionMode: boolean;
    isDirectAttachStorage: boolean;
    hasLegacyExecutionMode: boolean;
    currentExecutionMode: string;
    managedExecutionModeLabel: string;
}>();

const emit = defineEmits<{ changeExecutionMode: [value: string] }>();

const { t } = useI18n();
const { statusLabel, executionModeLabel, maturityLabel } = useEnvironmentLabels();
type McpCapabilityLane = "host" | "mxc" | "docker-frozen" | "unknown";
const mcpCapabilityLane = computed<McpCapabilityLane>(() => {
    const mode = String(props.environment.executionMode ?? "").trim();
    if (mode === "docker") return "docker-frozen";
    if (mode === "windows-host") return "host";
    if (mode === "windows-mxc") return "mxc";
    return "unknown";
});
const mcpCapabilityLines = computed<string[]>(() => {
    switch (mcpCapabilityLane.value) {
        case "docker-frozen":
            return [
                t("workspace.mcpCapabilityDockerFrozen"),
                t("workspace.mcpCapabilityDockerNoFallback"),
            ];
        case "host":
            return [
                t("workspace.mcpCapabilityHostProcess"),
                t("workspace.mcpCapabilityHostAdvisory"),
            ];
        case "mxc":
            return [
                t("workspace.mcpCapabilityMxcHostProcess"),
                t("workspace.mcpCapabilityMxcBoundary"),
            ];
        default:
            return [t("workspace.mcpCapabilityUnknown")];
    }
});
const executionStatusIcon = computed(() =>
    executionSpecSnapshot.value?.status === "assigned" ? CircleCheck : CircleHelp,
);
const executionStatusClass = computed(() =>
    executionSpecSnapshot.value?.status === "assigned"
        ? "text-emerald-700 dark:text-emerald-300"
        : "text-muted-foreground",
);

/**
 * task-91：执行配置快照 —— `executionSpec` 优先，旧的 `assignment` 兜底。
 *
 * <p>**两者都缺 ≠ status 值不认识**：前者是「服务端还没探测到这一层」，后者是「有快照但值不在词表里」。
 * 原先模板在同一处重复三遍这个取值表达式，且「未探测」分支用了两侧都不存在的
 * `workspace.environmentStatusUnprobed` ⇒ 用户看到的是裸 key。这里收敛成一个 computed，
 * 让「未探测」只剩一个判断点。</p>
 */
const executionSpecSnapshot = computed(
    () => props.environment.executionSpec ?? props.environment.assignment ?? null,
);

/**
 * task-53 item 1：执行配置摘要（41 位 hex）。**不折行**是判据的一部分 —— 原先是
 * `break-all` 让它在字符串中间折断（`…e83b10` / `c060f61caaff8a`），一个值看起来像两个。
 * 这里只在可见层截断（CSS `truncate`，完整值留在 `title` 与复制按钮里），
 * 所以「缩短显示」不等于「丢失信息」。
 */
const specDigest = computed(() => {
    const raw = executionSpecSnapshot.value?.sandboxSpecHash;
    return typeof raw === "string" && raw.trim().length > 0 ? raw : null;
});

const digestCopied = ref(false);
// task-1026 F26：完整指纹默认折叠，首屏只留「与运行时比对用」的人话说明。
const digestOpen = ref(false);
function copySpecDigest(): void {
    const value = specDigest.value;
    if (!value) return;
    void navigator.clipboard
        .writeText(value)
        .then(() => {
            digestCopied.value = true;
            toast.success(t("workspace.environmentDigestCopied"));
            globalThis.setTimeout(() => {
                digestCopied.value = false;
            }, 2000);
        })
        .catch((cause: unknown) => {
            // 复制失败必须可感知：静默失败会让用户以为已复制（exception-audit 同口径）。
            logger.warn("Failed to copy spec digest", cause);
            toast.error(t("workspace.environmentDigestCopyFailed"));
        });
}

/**
 * 模板仍写 `handleExecutionModeChange(...)`（逐字搬移）。这里只把值原样 emit 给父视图 ——
 * 切换要发请求、失败要按 400/409 分流并回滚选中值（PLAN-0384 T2.4 / MXC 探活失败口径），
 * 那些都在父视图，本组件不碰数据层。
 */
function handleExecutionModeChange(value: string): void {
    emit("changeExecutionMode", value);
}
</script>

<template>
    <article class="rounded-lg border bg-card/50 p-5">
        <h2 class="font-medium">{{ t("workspace.environmentExecutionTitle") }}</h2>
        <div
            class="mt-3 rounded-md border bg-muted/20 p-3 text-xs"
            data-testid="workspace-mcp-capability"
            :data-lane="mcpCapabilityLane"
        >
            <p class="font-medium">{{ t("workspace.mcpCapabilityTitle") }}</p>
            <ul class="mt-1 space-y-1 text-muted-foreground">
                <li
                    v-for="(line, index) in mcpCapabilityLines"
                    :key="`${mcpCapabilityLane}-${index}`"
                    data-testid="workspace-mcp-capability-line"
                >
                    {{ line }}
                </li>
            </ul>
        </div>
        <dl class="mt-4 grid gap-x-6 gap-y-4 text-sm xl:grid-cols-2">
            <div class="flex items-start justify-between gap-4">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("workspace.environmentFieldStatus") }}
                </dt>
                <dd
                    data-testid="workspace-execution-spec-status"
                    :title="executionSpecSnapshot?.status ?? ''"
                    :data-value="executionSpecSnapshot?.status ?? ''"
                    class="flex items-center gap-2 font-medium"
                >
                    <component
                        :is="executionStatusIcon"
                        class="size-4 shrink-0"
                        :class="executionStatusClass"
                        aria-hidden="true"
                    />
                    {{
                        // task-53 item 2 第二层：整个 executionSpec 缺失（CP 未给 / 未探测）
                        // 与「值不认识」是两件事 —— 前者应说「未探测」，后者才是「未知状态」。
                        // 把两者合并会让"还没探测"看起来像"探测结论异常"。
                        executionSpecSnapshot?.status
                            ? statusLabel(executionSpecSnapshot.status ?? "")
                            : t("workspace.environmentStatusUnprobed")
                    }}
                    <!-- task-91：只给状态词等于没话说，这里补一句「是什么 + 能做什么」。
                                         形态与同卡 storageModeFrozen 的提示一致。 -->
                    <p
                        v-if="!executionSpecSnapshot?.status"
                        data-testid="workspace-execution-spec-unprobed-hint"
                        class="mt-1 text-xs text-muted-foreground"
                    >
                        {{ t("workspace.environmentStatusUnprobedHint") }}
                    </p>
                </dd>
            </div>
            <div class="min-w-0">
                <div class="flex items-start justify-between gap-4">
                    <dt id="workspace-execution-mode-label" class="shrink-0 text-muted-foreground">
                        {{ t("workspace.environmentFieldExecutionMode") }}
                    </dt>
                    <dd v-if="isDirectAttachStorage" class="min-w-0 text-right">
                        <Select
                            :model-value="
                                selectedExecutionMode ||
                                (hasLegacyExecutionMode ? '__legacy_unknown__' : '')
                            "
                            :disabled="changingExecutionMode"
                            @update:model-value="
                                (value) =>
                                    handleExecutionModeChange(
                                        String(value === '__legacy_unknown__' ? '' : (value ?? '')),
                                    )
                            "
                        >
                            <SelectTrigger
                                class="rounded border bg-background px-2 py-1 text-xs"
                                aria-labelledby="workspace-execution-mode-label"
                                aria-describedby="workspace-execution-mode-hint"
                                data-testid="workspace-execution-mode"
                            >
                                <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem
                                    v-if="hasLegacyExecutionMode"
                                    :value="currentExecutionMode || '__legacy_unknown__'"
                                    disabled
                                    data-testid="workspace-execution-mode-legacy"
                                >
                                    {{ executionModeLabel(currentExecutionMode) }}（{{
                                        t("workspace.executionModeLegacy")
                                    }}）
                                </SelectItem>
                                <SelectItem
                                    v-for="mode in DIRECT_ATTACH_EXECUTION_MODES"
                                    :key="mode"
                                    :value="mode"
                                    :title="mode"
                                    :data-value="mode"
                                >
                                    {{ executionModeLabel(mode) }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                        <p
                            id="workspace-execution-mode-hint"
                            class="mt-1 text-left text-xs text-muted-foreground"
                            data-testid="workspace-execution-mode-hint"
                        >
                            {{ t("workspace.executionModeDirectHint") }}
                        </p>
                    </dd>
                    <dd
                        v-else
                        class="min-w-0 text-right"
                        data-testid="workspace-execution-mode-fixed"
                        :title="currentExecutionMode"
                        :data-value="currentExecutionMode"
                    >
                        {{ executionModeLabel(currentExecutionMode) }}
                        <span class="ml-1 text-xs text-muted-foreground">
                            {{ managedExecutionModeLabel }}
                        </span>
                        <p
                            id="workspace-execution-mode-hint"
                            class="mt-1 text-left text-xs text-muted-foreground"
                            data-testid="workspace-execution-mode-hint"
                        >
                            {{ t("workspace.executionModeManagedHint") }}
                        </p>
                    </dd>
                </div>
            </div>
            <div
                v-if="environment.capability"
                class="flex min-w-0 items-start justify-between gap-3"
            >
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("workspace.environmentFieldCapability") }}
                </dt>
                <dd
                    :class="
                        environment.capability.available
                            ? 'text-emerald-700 dark:text-emerald-300'
                            : 'text-amber-700 dark:text-amber-300'
                    "
                    class="flex min-w-0 items-start justify-end gap-2 text-right"
                >
                    <component
                        :is="environment.capability.available ? CircleCheck : TriangleAlert"
                        class="mt-0.5 size-4 shrink-0"
                        aria-hidden="true"
                    />
                    {{
                        environment.capability.available
                            ? t("workspace.environmentCapabilityAvailable", {
                                  maturity: maturityLabel(environment.capability.maturity),
                              })
                            : t("workspace.environmentCapabilityUnavailable", {
                                  reason:
                                      environment.capability.reason ??
                                      t("workspace.environmentCapabilityReasonUnknown"),
                              })
                    }}
                </dd>
            </div>
            <div class="flex items-start justify-between gap-4">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("workspace.environmentFieldGeneration") }}
                </dt>
                <dd>
                    {{ executionSpecSnapshot?.generation ?? "—" }}
                </dd>
            </div>
            <div class="flex items-start justify-between gap-4">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("workspace.environmentFieldSpecHash") }}
                </dt>
                <!--
                                    task-53 item 1：完整值必须可复制，所以复制入口常驻。
                                    task-1026 F26：默认不上屏长 hex —— 先给一行「与运行时比对用」，
                                    完整指纹收进折叠区；展开后仍用 break-all 完整可读（折叠 ≠ 丢信息）。
                                -->
                <dd v-if="specDigest" class="flex min-w-0 flex-col items-end gap-1">
                    <p
                        class="text-right text-xs text-muted-foreground"
                        data-testid="workspace-spec-digest-summary"
                    >
                        {{ t("workspace.environmentSpecDigestSummary") }}
                    </p>
                    <div class="flex items-center justify-end gap-2">
                        <Button
                            variant="ghost"
                            size="sm"
                            class="shrink-0 px-1 text-xs"
                            data-testid="workspace-spec-digest-copy"
                            @click="copySpecDigest"
                        >
                            {{ t("workspace.environmentCopyDigest") }}
                        </Button>
                        <Collapsible v-model:open="digestOpen">
                            <CollapsibleTrigger as-child>
                                <Button
                                    variant="ghost"
                                    size="sm"
                                    class="shrink-0 px-1 text-xs"
                                    :aria-expanded="digestOpen"
                                    data-testid="workspace-spec-digest-toggle"
                                >
                                    {{
                                        digestOpen
                                            ? t("workspace.environmentSpecDigestHide")
                                            : t("workspace.environmentSpecDigestShow")
                                    }}
                                </Button>
                            </CollapsibleTrigger>
                            <CollapsibleContent>
                                <span
                                    class="break-all font-mono text-xs"
                                    :title="specDigest"
                                    data-testid="workspace-spec-digest"
                                    >{{ specDigest }}</span
                                >
                            </CollapsibleContent>
                        </Collapsible>
                    </div>
                </dd>
                <dd v-else class="font-mono text-right">
                    {{ t("workspace.environmentValueNone") }}
                </dd>
            </div>
        </dl>
    </article>
</template>
