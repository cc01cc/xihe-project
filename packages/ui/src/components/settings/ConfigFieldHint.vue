<script setup lang="ts">
/**
 * task-1523: one hint line beside a config field.
 *
 * The server's rejection text wins when present (task-1523a: the front end never
 * rewrites or infers a limit). Otherwise the declared range CP sent in
 * `meta[].bounds` is shown verbatim. An empty range renders nothing.
 */
const props = defineProps<{
    error?: string;
    range?: string;
    testIdBase: string;
}>();
</script>

<template>
    <span
        v-if="props.error || props.range"
        :data-testid="
            props.error
                ? `config-server-error-${props.testIdBase}`
                : `config-bounds-${props.testIdBase}`
        "
        class="shrink-0 text-xs"
        :class="props.error ? 'text-destructive' : 'text-muted-foreground'"
        >{{ props.error || props.range }}</span
    >
</template>
