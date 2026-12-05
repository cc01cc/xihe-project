<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { ArrowUpRight, AtSign, Clock3, Link2 } from "@lucide/vue";
import EntityLink from "./EntityLink.vue";
import type { EntityRef } from "../lib/entityRoutes";
import type { EntityPeekProjection } from "../lib/entityPeek";
import { entityPeekFallback, entityPeekProjection } from "../lib/entityPeek";

const { t } = useI18n();

const props = withDefaults(
    defineProps<{
        refValue: EntityRef;
        /** Caller-owned read-only projection; null falls back to a stable ref label. */
        projection?: EntityPeekProjection | null;
        /** Optional refs shown as links inside the preview. */
        refs?: EntityRef[];
        /**
         * Standalone previews mount inside a trigger that already owns navigation
         * (a button card). Hiding the footer keeps one interactive target per card.
         */
        showOpenLink?: boolean;
    }>(),
    {
        projection: null,
        refs: () => [],
        showOpenLink: true,
    },
);

const view = computed(
    () =>
        entityPeekProjection(props.refValue, props.projection) ??
        entityPeekFallback(props.refValue),
);
const linkRefs = computed(() => (view.value.refs?.length ? view.value.refs : props.refs));
const kindLabel = computed(() => t(`common.entityPeek.kind.${props.refValue.kind}`));
const statusLabel = computed(() => view.value.statusLabel ?? view.value.status ?? null);
</script>

<template>
    <div
        class="min-w-0 rounded-lg border border-border bg-card p-3 text-left shadow-sm"
        data-testid="entity-peek"
        :data-entity-kind="refValue.kind"
        :data-entity-id="refValue.id"
    >
        <div class="flex min-w-0 flex-wrap items-baseline justify-between gap-2">
            <div class="min-w-0">
                <p class="text-[11px] font-medium tracking-wide text-muted-foreground uppercase">
                    {{ kindLabel }}
                </p>
                <h3 class="mt-0.5 min-w-0 truncate text-sm font-semibold">
                    <EntityLink
                        :refValue="refValue"
                        class="rounded-sm outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    >
                        {{ view.masked ? t("common.entityPeek.maskedTitle") : view.title }}
                    </EntityLink>
                </h3>
            </div>
        </div>

        <p v-if="view.subtitle" class="mt-1 min-w-0 truncate text-xs text-muted-foreground">
            {{ view.subtitle }}
        </p>
        <p v-if="view.summary" class="mt-1 line-clamp-3 text-xs text-foreground/80">
            {{ view.summary }}
        </p>

        <dl class="mt-2 flex min-w-0 flex-wrap gap-x-3 gap-y-1 text-[11px] text-muted-foreground">
            <div v-if="statusLabel" class="inline-flex min-w-0 items-center gap-1">
                <dt class="sr-only">{{ t("common.entityPeek.statusLabel") }}</dt>
                <dd class="truncate">{{ statusLabel }}</dd>
            </div>
            <div v-if="view.timeLabel" class="inline-flex min-w-0 items-center gap-1">
                <Clock3 class="size-3 shrink-0" aria-hidden="true" />
                <dt class="sr-only">{{ t("common.entityPeek.timeLabel") }}</dt>
                <dd class="truncate">{{ view.timeLabel }}</dd>
            </div>
            <div v-if="view.participants?.length" class="inline-flex min-w-0 items-center gap-1">
                <AtSign class="size-3 shrink-0" aria-hidden="true" />
                <dt class="sr-only">{{ t("common.entityPeek.participantsLabel") }}</dt>
                <dd class="truncate">{{ view.participants.join(" · ") }}</dd>
            </div>
        </dl>

        <ul v-if="linkRefs.length" class="mt-2 flex min-w-0 flex-wrap gap-x-3 gap-y-1">
            <li v-for="link in linkRefs" :key="`${link.kind}:${link.id}`">
                <EntityLink
                    :refValue="link"
                    class="inline-flex max-w-full items-center gap-0.5 truncate rounded-sm text-[11px] text-muted-foreground outline-none focus-visible:ring-2 focus-visible:ring-ring"
                >
                    <Link2 class="size-3 shrink-0" aria-hidden="true" />
                    {{ t(`common.entityPeek.kind.${link.kind}`) }}
                </EntityLink>
            </li>
        </ul>

        <EntityLink
            v-if="props.showOpenLink"
            :refValue="refValue"
            class="mt-2 inline-flex items-center gap-0.5 rounded text-xs font-medium text-primary outline-none focus-visible:ring-2 focus-visible:ring-ring"
        >
            {{ t("common.entityPeek.open") }}
            <ArrowUpRight class="size-3.5" aria-hidden="true" />
        </EntityLink>
    </div>
</template>
