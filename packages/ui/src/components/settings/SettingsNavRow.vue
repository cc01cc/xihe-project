<script setup lang="ts">
import { computed } from "vue";
import { RouterLink } from "vue-router";

/**
 * task-1433：设置区共享行原语。
 *
 * <p>侧栏导航与模板列表此前各写一套 `min-h` / `px` / hover 态，行间又没有 gap
 * （`gap-0.5` = 2px），用户看到的是「按钮粘在一起」。这里只收敛**版式契约**：
 * 最小高度、水平内边距、圆角、过渡、焦点环；颜色与选中态仍由调用方的语义 class 决定。</p>
 *
 * <p>`plain` 用于「整行是一个容器」的场景（模板行内还有第二行元信息），
 * 这时不要在行上强行套 `flex items-center`，否则子块会被压扁。</p>
 */
const props = withDefaults(
    defineProps<{
        /** 传了就渲染成 router-link；不传渲染成 div（容器场景）。 */
        to?: string;
        /** 选中态（供 `data-nav-active` 断言；视觉仍由调用方 class 控制）。 */
        active?: boolean;
        /** 容器形态：去掉 flex/min-h，只保留圆角与过渡。 */
        plain?: boolean;
    }>(),
    { to: undefined, active: false, plain: false },
);

const root = computed(() => (props.to ? RouterLink : "div"));
const rowClass = computed(() =>
    props.plain
        ? "min-w-0 rounded-md transition-colors focus-within:outline-none focus-within:ring-2 focus-within:ring-ring focus-within:ring-offset-1"
        : "flex min-h-8 min-w-0 items-center gap-2 rounded-md px-2 py-1.5 text-sm transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-1",
);
</script>

<template>
    <component :is="root" :to="to" :data-nav-active="active ? 'true' : undefined" :class="rowClass">
        <slot />
    </component>
</template>
