<script setup lang="ts">
import type { HTMLAttributes } from "vue";
import type { AlertVariants } from ".";
import { cn } from "@/lib/utils";
import { alertVariants } from ".";

const props = defineProps<{
    class?: HTMLAttributes["class"];
    variant?: AlertVariants["variant"];
    role?: "alert" | "status";
}>();
</script>

<template>
    <div
        data-slot="alert"
        :data-variant="props.variant ?? 'default'"
        :class="cn(alertVariants({ variant }), props.class)"
        :role="props.role ?? 'alert'"
    >
        <slot />
    </div>
</template>
