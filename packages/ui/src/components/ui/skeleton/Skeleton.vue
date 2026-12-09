<script setup lang="ts">
import type { HTMLAttributes } from "vue";
import { cn } from "@/lib/utils";

interface SkeletonProps {
    class?: HTMLAttributes["class"];
}

const props = defineProps<SkeletonProps>();
</script>

<template>
    <div
        data-slot="skeleton"
        aria-hidden="true"
        :class="cn('bg-muted rounded-md animate-pulse motion-reduce:animate-none', props.class)"
    />
</template>
