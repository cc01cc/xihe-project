<script setup lang="ts">
/**
 * Brief emphasis for an entity that appeared or was replaced in place. It never
 * changes data; it only toggles a ring/background for `durationMs`, then returns
 * to the caller's normal surface. Mount flashes are opt-in so a page that restores
 * history does not strobe every row.
 */
import { onBeforeUnmount, onMounted, ref, watch } from "vue";

const props = withDefaults(
    defineProps<{
        entityKey: string;
        flashOnMount?: boolean;
        durationMs?: number;
        testid?: string;
    }>(),
    {
        flashOnMount: false,
        durationMs: 900,
        testid: "new-entity-flash",
    },
);

const flashing = ref(false);
let timer: ReturnType<typeof setTimeout> | null = null;

function stop(): void {
    if (timer !== null) {
        clearTimeout(timer);
        timer = null;
    }
    flashing.value = false;
}

function flash(): void {
    stop();
    flashing.value = true;
    timer = setTimeout(stop, Math.max(0, props.durationMs));
}

watch(
    () => props.entityKey,
    (next, previous) => {
        if (previous !== undefined && next !== previous) flash();
    },
);

onMounted(() => {
    if (props.flashOnMount) flash();
});
onBeforeUnmount(stop);
</script>

<template>
    <div
        :data-testid="props.testid"
        :data-new-entity-flash="flashing ? 'true' : 'false'"
        :class="
            flashing
                ? 'rounded-md bg-primary/5 ring-1 ring-primary/40 transition-[background-color,box-shadow] duration-500 motion-reduce:transition-none'
                : 'rounded-md transition-[background-color,box-shadow] duration-500 motion-reduce:transition-none'
        "
    >
        <slot />
    </div>
</template>
