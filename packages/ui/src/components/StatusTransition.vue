<script setup lang="ts">
/**
 * Crossfades the visible status word when the caller's state changes. The state
 * key is supplied by the caller (wire status, run tier, ...) so the component
 * carries no business mapping. `mode="out-in"` keeps two words from overlapping
 * inside a narrow process row.
 */
import { computed } from "vue";

const props = withDefaults(
    defineProps<{
        state: string;
        label?: string;
        live?: boolean;
    }>(),
    {
        live: true,
    },
);

const text = computed(() => props.label ?? "");
</script>

<template>
    <span
        :key="props.state"
        class="motion-status-swap inline-block"
        :data-status-state="props.state"
        :aria-live="props.live ? 'polite' : undefined"
    >
        <slot>{{ text }}</slot>
    </span>
</template>
