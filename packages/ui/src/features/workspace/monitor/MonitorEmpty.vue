<script setup lang="ts">
import type { HTMLAttributes } from "vue";
import { Empty, EmptyHeader, EmptyTitle } from "@/components/ui/empty";
import { cn } from "@/lib/utils";

const props = defineProps<{
    label: string;
    testid: string;
    class?: HTMLAttributes["class"];
}>();
</script>

<template>
    <Empty :data-testid="testid" role="status" :class="cn('border-0', props.class)">
        <EmptyHeader>
            <EmptyTitle class="text-xs">{{ label }}</EmptyTitle>
        </EmptyHeader>
    </Empty>
</template>
