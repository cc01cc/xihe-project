<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { ChevronDown } from "@lucide/vue";
import EntityPeekTrigger from "../../../components/EntityPeekTrigger.vue";
import { formatDateTime } from "../../../lib/dateFormat";
import { shortId } from "../../../lib/shortId";
import { Badge, StatusBadge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import type { EntityPeekProjection } from "../../../lib/entityPeek";
import type { EntityRef } from "../../../lib/entityRoutes";

const props = defineProps<{
    row: {
        id: string;
        workspaceId: string | null;
        channel: "broadcast" | "discussion" | "system" | "incident";
        title: string;
        body: string;
        visibility: "private" | "workspace" | "instance";
        notify: "none" | "digest" | "immediate";
        authorId: string;
        createdAt: string;
        read: boolean;
    };
    channelLabel: string;
    visibilityLabel: string;
    notifyLabel: string;
    expanded: boolean;
    highlighted: boolean;
}>();

const emit = defineEmits<{ toggle: [] }>();

const { t } = useI18n();

const refValue = computed<EntityRef>(() => ({
    kind: "announcement",
    id: props.row.id,
    workspaceId: props.row.workspaceId,
}));

const peek = computed<EntityPeekProjection>(() => ({
    kind: "announcement",
    id: props.row.id,
    workspaceId: props.row.workspaceId,
    title: props.row.title,
    subtitle: props.channelLabel,
    summary: props.row.body,
    timeLabel: formatDateTime(props.row.createdAt),
    participants: [shortId(props.row.authorId)],
}));
</script>

<template>
    <article
        class="overflow-hidden rounded-md border transition-colors"
        :class="highlighted ? 'border-primary ring-2 ring-primary/40' : 'border-border/60'"
        :data-testid="`notifications-announcement-${row.id}`"
        :data-announcement-id="row.id"
        :data-focused="highlighted ? 'true' : undefined"
    >
        <div class="flex w-full items-center gap-2 px-3 py-2 text-left">
            <Badge variant="outline" class="shrink-0 text-[11px] text-muted-foreground">
                {{ channelLabel }}
            </Badge>
            <EntityPeekTrigger
                class="min-w-0 flex-1"
                :ref-value="refValue"
                :projection="peek"
                trigger-class="block min-w-0 truncate text-sm font-medium underline-offset-4 hover:underline focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                :data-testid="`notifications-announcement-link-${row.id}`"
            >
                {{ row.title }}
            </EntityPeekTrigger>
            <StatusBadge
                v-if="!row.read"
                tone="accent"
                :label="t('userQuestions.announcements.unread')"
                class="shrink-0 text-[10px]"
            />
            <span class="shrink-0 text-xs text-muted-foreground">
                {{ formatDateTime(row.createdAt) }}
            </span>
            <Button
                type="button"
                variant="ghost"
                size="icon-xs"
                class="shrink-0 text-muted-foreground"
                :aria-expanded="expanded"
                :aria-label="row.title"
                :title="row.title"
                :data-testid="`notifications-announcement-toggle-${row.id}`"
                @click="emit('toggle')"
            >
                <ChevronDown
                    class="size-3.5 transition-transform"
                    :class="expanded ? 'rotate-180' : ''"
                    aria-hidden="true"
                />
            </Button>
        </div>
        <div v-if="expanded" class="border-t border-border/60 px-3 py-2">
            <p class="whitespace-pre-wrap text-sm">{{ row.body }}</p>
            <div class="mt-2 flex flex-wrap items-center gap-2 text-[11px] text-muted-foreground">
                <span>{{ visibilityLabel }}</span>
                <span>·</span>
                <span>{{ notifyLabel }}</span>
                <span>·</span>
                <span>{{ shortId(row.authorId) }}</span>
            </div>
        </div>
    </article>
</template>
