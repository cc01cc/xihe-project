<script setup lang="ts">
/**
 * Preview shell for a caller-owned trigger that already performs navigation or selection.
 * The shared trigger owns the interactive Popover; this slot keeps buttons and links out of
 * each other's DOM and uses the same read-only projection as EntityPeekTrigger.
 */
import EntityPeekTrigger from "./EntityPeekTrigger.vue";
import type { EntityRef } from "../lib/entityRoutes";
import type { EntityPeekProjection } from "../lib/entityPeek";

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
    <EntityPeekTrigger
        :ref-value="props.refValue"
        :projection="props.projection"
        :show-open-link="false"
    >
        <template #trigger>
            <slot />
        </template>
    </EntityPeekTrigger>
</template>
