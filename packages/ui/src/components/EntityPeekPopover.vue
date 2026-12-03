<script setup lang="ts">
/**
 * Hover/focus preview for a trigger that is not itself a link.
 *
 * `EntityPeekTrigger` covers the common "previewable link" case. Cards rendered as
 * buttons (run anchors, calendar rows) already navigate on click, so wrapping another
 * anchor inside them would create `button > a`. This shell keeps the same HoverCard,
 * but the caller owns the trigger element and navigation; only the read-only preview
 * is shared.
 */
import EntityPeek from "./EntityPeek.vue";
import type { EntityRef } from "../lib/entityRoutes";
import type { EntityPeekProjection } from "../lib/entityPeek";
import { HoverCard, HoverCardContent, HoverCardTrigger } from "./ui/hover-card";

const props = withDefaults(
    defineProps<{
        refValue: EntityRef;
        projection?: EntityPeekProjection | null;
    }>(),
    {
        projection: null,
    },
);
</script>

<template>
    <HoverCard :open-delay="250" :close-delay="150">
        <HoverCardTrigger as-child>
            <!-- as-child forwards HoverCard's interaction bindings to this slot element. -->
            <slot />
        </HoverCardTrigger>
        <HoverCardContent class="w-80 p-0" data-testid="entity-peek-popover">
            <EntityPeek
                :ref-value="props.refValue"
                :projection="props.projection"
                :show-open-link="false"
            />
        </HoverCardContent>
    </HoverCard>
</template>
