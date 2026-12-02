<script setup lang="ts">
import { formatDateTime } from "../../../lib/dateFormat";
import { AVAILABILITY_LABELS, type CalendarBusyBlock } from "./calendarTypes";

defineProps<{
    workspaceId: string;
    windowLabel: string;
    loading: boolean;
    error: string;
    blocks: CalendarBusyBlock[];
}>();

const copy = {
    teamBusy: "团队忙闲",
    teamBusyHint: "工作区成员只看到时间块、归属与忙闲，不显示日程标题、说明或参与者。",
    teamBusyLoading: "团队忙闲加载中…",
    teamBusyFailed: "团队忙闲加载失败",
    teamBusyEmpty: "此时间窗内没有可显示的忙闲块",
    noWorkspace: "通过 ?workspaceId 打开工作区过滤后，才显示团队忙闲。",
    busyWindow: "时间窗",
} as const;
</script>

<template>
    <aside
        class="min-w-0 self-start rounded-lg border border-border bg-muted/20 p-3"
        data-testid="calendar-team-busy"
    >
        <div class="flex flex-wrap items-center justify-between gap-2">
            <div class="min-w-0">
                <h2 class="text-sm font-medium">{{ copy.teamBusy }}</h2>
                <p class="text-xs text-muted-foreground">{{ copy.teamBusyHint }}</p>
            </div>
            <span class="shrink-0 text-xs text-muted-foreground">
                {{ copy.busyWindow }} · {{ windowLabel }}
            </span>
        </div>
        <p v-if="!workspaceId" class="mt-2 text-xs text-muted-foreground">
            {{ copy.noWorkspace }}
        </p>
        <p v-else-if="loading" class="mt-2 text-xs text-muted-foreground">
            {{ copy.teamBusyLoading }}
        </p>
        <p v-else-if="error" class="mt-2 text-xs text-destructive" role="alert">
            {{ copy.teamBusyFailed }}
        </p>
        <p v-else-if="blocks.length === 0" class="mt-2 text-xs text-muted-foreground">
            {{ copy.teamBusyEmpty }}
        </p>
        <div v-else class="mt-2 flex min-w-0 flex-col gap-1.5">
            <span
                v-for="block in blocks"
                :key="`${block.ownerUserId}:${block.startsAt}:${block.endsAt}`"
                class="min-w-0 rounded border border-border bg-background px-2 py-1 text-[11px]"
            >
                <span class="block truncate font-medium">{{ block.ownerUserId.slice(0, 8) }}</span>
                <span class="block text-muted-foreground">
                    {{ AVAILABILITY_LABELS[block.availability] }} ·
                    {{ formatDateTime(block.startsAt, "—") }}–{{
                        formatDateTime(block.endsAt, "—")
                    }}
                </span>
            </span>
        </div>
    </aside>
</template>
