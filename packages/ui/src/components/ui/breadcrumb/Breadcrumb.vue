<script lang="ts" setup>
import type { HTMLAttributes } from "vue";
import { useT } from "@/i18n/useT";
import { cn } from "@/lib/utils";

const props = defineProps<{
    class?: HTMLAttributes["class"];
}>();

// 上游 shadcn-vue 的 aria-label 是英文字面量；i18n 门要求走 t。
const t = useT();
</script>

<template>
    <nav :aria-label="t('common.breadcrumb')" data-slot="breadcrumb" :class="cn('', props.class)">
        <slot />
    </nav>
</template>
