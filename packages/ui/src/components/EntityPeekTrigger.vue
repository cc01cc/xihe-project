<script setup lang="ts">
import { computed } from "vue";
import EntityPeek from "./EntityPeek.vue";
import EntityLink from "./EntityLink.vue";
import type { EntityRef } from "../lib/entityRoutes";
import type { EntityPeekProjection } from "../lib/entityPeek";
import { HoverCard, HoverCardContent, HoverCardTrigger } from "./ui/hover-card";

defineOptions({ inheritAttrs: false });

const props = withDefaults(
    defineProps<{
        refValue: EntityRef;
        projection?: EntityPeekProjection | null;
        label?: string;
        triggerClass?: string;
    }>(),
    {
        projection: null,
        label: undefined,
        triggerClass: "",
    },
);

const text = computed(
    () => props.label ?? props.projection?.title ?? `${props.refValue.kind}:${props.refValue.id}`,
);
</script>

<template>
    <HoverCard :open-delay="250" :close-delay="150">
        <HoverCardTrigger as-child>
            <EntityLink
                :refValue="refValue"
                :class="triggerClass"
                v-bind="$attrs"
                data-entity-peek-trigger
            >
                <slot>{{ text }}</slot>
            </EntityLink>
        </HoverCardTrigger>
        <HoverCardContent class="w-80 p-0" data-testid="entity-peek-popover">
            <EntityPeek :ref-value="refValue" :projection="projection" />
        </HoverCardContent>
    </HoverCard>
</template>
