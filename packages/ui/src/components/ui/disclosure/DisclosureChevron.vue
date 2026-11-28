<script setup lang="ts">
import { ChevronRight } from "@lucide/vue";

defineProps<{ expanded: boolean }>();
</script>

<template>
    <ChevronRight
        class="size-3.5 shrink-0 text-muted-foreground transition-transform duration-150"
        :class="expanded ? 'rotate-90' : ''"
        :stroke-width="2"
        aria-hidden="true"
    />
</template>
