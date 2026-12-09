<script setup lang="ts">
import type { Component, HTMLAttributes } from "vue";
import type { BadgeVariants } from ".";
import type { StatusTone } from "./types";
import Badge from "./Badge.vue";

const props = withDefaults(
    defineProps<{
        tone?: StatusTone;
        label: string;
        icon?: Component;
        class?: HTMLAttributes["class"];
    }>(),
    {
        tone: "neutral",
    },
);

const variantByTone: Record<StatusTone, BadgeVariants["variant"]> = {
    neutral: "outline",
    accent: "secondary",
    success: "success",
    warning: "warning",
    danger: "destructive",
    info: "info",
};
</script>

<template>
    <Badge :variant="variantByTone[props.tone]" :data-status-tone="props.tone" :class="props.class">
        <component :is="props.icon" v-if="props.icon" aria-hidden="true" />
        {{ props.label }}
    </Badge>
</template>
