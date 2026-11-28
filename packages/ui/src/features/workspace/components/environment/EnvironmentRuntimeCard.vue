<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { CircleCheck, CircleHelp, CircleX, Copy, TriangleAlert } from "@lucide/vue";
import { Button } from "../../../../components/ui/button";
import { formatDateTime } from "../../../../lib/dateFormat";
import { shortId } from "../../../../lib/shortId";
import { toast } from "vue-sonner";
import { useEnvironmentLabels } from "../../composables/useEnvironmentLabels";
import type { WorkspaceEnvironment } from "../../../../types";

/**
 * EnvironmentRuntimeCard — 运行时卡片（状态 / deviceId / 最后心跳 / 释放原因）。
 *
 * <p>task-1069 从 `pages/WorkspaceEnvironmentView.vue` 的 1130–1200 行逐字搬移。
 * 心跳格式化仍走 `lib/dateFormat` 唯一入口（task-73 / task-79 的四条取舍写在随本段
 * 搬来的注释里，判定未改）。</p>
 */
const props = defineProps<{ environment: WorkspaceEnvironment }>();

const { t } = useI18n();
const { statusLabel, releaseReasonLabel } = useEnvironmentLabels();
const runtimeStatus = computed(() =>
    String(props.environment.runtime.status ?? "")
        .trim()
        .toLowerCase(),
);
const runtimeVisual = computed(() => {
    switch (runtimeStatus.value) {
        case "ready":
            return {
                cls: "text-emerald-700 dark:text-emerald-300",
                icon: CircleCheck,
            };
        case "blocked":
        case "destroying":
        case "unavailable":
            return { cls: "text-red-700 dark:text-red-300", icon: CircleX };
        case "degraded":
        case "stale":
        case "paused":
        case "stopped":
        case "pending":
        case "materializing":
        case "unbound":
            return { cls: "text-amber-700 dark:text-amber-300", icon: TriangleAlert };
        default:
            return { cls: "text-muted-foreground", icon: CircleHelp };
    }
});

async function copyValue(value: string): Promise<void> {
    try {
        await navigator.clipboard.writeText(value);
        toast.success(t("common.shortIdCopiedShort"));
    } catch {
        toast.error(t("common.shortIdCopyFailed"));
    }
}
</script>

<template>
    <article class="rounded-lg border bg-card/50 p-5 md:col-span-2">
        <div class="flex items-center justify-between gap-3">
            <h2 class="font-medium">{{ t("workspace.environmentRuntimeTitle") }}</h2>
            <span class="text-xs text-muted-foreground">
                {{ t("workspace.environmentFieldLastHeartbeat") }}
            </span>
        </div>
        <dl class="mt-4 grid gap-x-8 gap-y-4 text-sm sm:grid-cols-2 lg:grid-cols-3">
            <div class="min-w-0">
                <dt class="text-muted-foreground">
                    {{ t("workspace.environmentFieldStatus") }}
                </dt>
                <dd
                    class="mt-1 flex items-center gap-2 font-medium"
                    :class="runtimeVisual.cls"
                    data-testid="workspace-runtime-status"
                    :title="environment.runtime.status"
                    :data-value="environment.runtime.status"
                >
                    <component
                        :is="runtimeVisual.icon"
                        class="size-4 shrink-0"
                        aria-hidden="true"
                    />
                    {{ statusLabel(environment.runtime.status) }}
                </dd>
            </div>
            <div class="min-w-0">
                <dt class="text-muted-foreground">
                    {{ t("workspace.environmentFieldDevice") }}
                </dt>
                <dd class="mt-1 flex min-w-0 items-center gap-2">
                    <code
                        class="min-w-0 truncate font-mono text-xs"
                        :title="environment.runtime.deviceId ?? ''"
                        data-testid="workspace-runtime-device-id"
                    >
                        {{
                            environment.runtime.deviceId
                                ? shortId(environment.runtime.deviceId)
                                : t("workspace.environmentValueNotObserved")
                        }}
                    </code>
                    <Button
                        v-if="environment.runtime.deviceId"
                        variant="ghost"
                        size="icon"
                        class="size-7 shrink-0"
                        :aria-label="t('common.shortIdCopyFullAria')"
                        :title="t('common.shortIdCopyFullAria')"
                        data-testid="workspace-runtime-device-copy"
                        @click="copyValue(environment.runtime.deviceId)"
                    >
                        <Copy class="size-3.5" aria-hidden="true" />
                    </Button>
                </dd>
            </div>
            <div class="min-w-0">
                <dt class="text-muted-foreground">
                    {{ t("workspace.environmentFieldLastHeartbeat") }}
                </dt>
                <!--
                                    task-79：`lastHeartbeatAt` 是 wire 上的 ISO 8601 原文
                                    （`2026-11-11T09:10:00Z`），此前**整条链没有任何格式化**，直接穿透到界面。
                                    经 task-73 的唯一入口（lib/dateFormat.ts）渲染后的三条取舍：
                                      · **带秒**（`seconds` 默认 true）：源头是 Runtime 心跳循环的 **30 s** 节拍
                                        （packages/runtime/src/heartbeat.rs:17 的 `Duration::from_secs(30)`），
                                        到分钟精度会让相邻两次心跳渲染成同一串 —— 用户分不出「活着且在跳」与
                                        「已经卡住 59 s」。同族先例是设置区 MonitoringView 的「最后更新」
                                        也显式 `{ seconds: true }`（freshness 读数的判据相同：用户多久以前见过它）。
                                      · **不传 timeZone**：默认本地墙上时间（与全站监控读数一致；入口文档明写
                                         不许为「统一」改 UTC）。
                                      · **`break-all` 撤掉**：格式化后串里已没有 T/Z 这类不可断点，唯一的断点是
                                         日期与时间之间的空格（天然断点）；留着 `break-all` 反而会在极窄容器里
                                         把 `2026/11/11 17:10:00` 从数字中间劈开。
                                      · **文案半边不改**：`environmentValueNotObserved`（未观测到 / Not observed）
                                         是**文案不是占位**，通过 `fallback` 参数传入 —— 缺值与不可解析两种情形都落
                                         这一句，不落 `—`。
                                -->
                <dd class="mt-1 font-medium" data-testid="workspace-runtime-last-heartbeat">
                    {{
                        formatDateTime(
                            environment.runtime.lastHeartbeatAt,
                            t("workspace.environmentValueNotObserved"),
                        )
                    }}
                </dd>
            </div>
            <div
                v-if="environment.runtime.reason"
                class="min-w-0"
                data-testid="workspace-runtime-reason"
            >
                <dt class="text-muted-foreground">
                    {{ t("workspace.environmentFieldReleaseStatus") }}
                </dt>
                <dd class="mt-1">
                    {{ releaseReasonLabel(environment.runtime.reason) }}
                </dd>
            </div>
        </dl>
    </article>
</template>
