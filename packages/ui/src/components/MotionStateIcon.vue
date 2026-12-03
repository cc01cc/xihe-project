<script setup lang="ts">
import { computed, useAttrs } from "vue";
import { Brain, CheckCircle2, CircleSlash, Clock3, LoaderCircle, XCircle } from "@lucide/vue";
import type { Component } from "vue";

export type MotionState = "thinking" | "running" | "pending" | "completed" | "failed" | "cancelled";

const props = withDefaults(
    defineProps<{
        state?: MotionState;
        /** Optional override for a non-standard terminal icon. */
        icon?: Component;
        size?: string;
    }>(),
    {
        state: "running",
        size: "size-3.5",
    },
);

const attrs = useAttrs();

const defaultIcon = computed<Component>(() => {
    switch (props.state) {
        case "thinking":
            return Brain;
        case "running":
            return LoaderCircle;
        case "pending":
            return Clock3;
        case "completed":
            return CheckCircle2;
        case "failed":
            return XCircle;
        case "cancelled":
            return CircleSlash;
    }
});

const motionClass = computed(() => {
    switch (props.state) {
        case "thinking":
            return "motion-state-thinking";
        case "running":
            return "motion-state-running animate-spin motion-reduce:animate-none";
        case "pending":
            return "motion-state-pending";
        case "completed":
            return "motion-state-completed";
        case "failed":
            return "motion-state-failed";
        case "cancelled":
            return "motion-state-cancelled";
    }
});

const sizeClass = computed(() => {
    const callerClass = String(attrs.class ?? "");
    return /\b(?:size|h|w)-/.test(callerClass) ? "" : props.size;
});
</script>

<template>
    <component
        :is="props.icon ?? defaultIcon"
        :class="[sizeClass, motionClass]"
        aria-hidden="true"
        :data-motion-state="props.state"
    />
</template>
