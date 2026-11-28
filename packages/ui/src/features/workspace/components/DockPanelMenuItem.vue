<script setup lang="ts">
import { DropdownMenuCheckboxItem, DropdownMenuItem } from "../../../components/ui/dropdown-menu";
import type { DockMenuItem } from "./workspaceDockTabs";

/**
 * task-1468：一处渲染两种菜单项。实例策略来自调用方的面板注册表 —— 单例用
 * `menuitemcheckbox` 勾选表达已打开，多例用普通 `menuitem`，两类都不带「已打开」后缀。
 */
defineProps<{ entry: DockMenuItem }>();
const emit = defineEmits<{ select: [] }>();
</script>

<template>
    <DropdownMenuCheckboxItem
        v-if="!entry.multiInstance"
        :data-testid="entry.testid"
        :model-value="entry.checked"
        class="justify-start gap-2"
        @select="emit('select')"
    >
        <span class="min-w-0 flex-1 truncate">{{ entry.label }}</span>
    </DropdownMenuCheckboxItem>
    <DropdownMenuItem
        v-else
        :data-testid="entry.testid"
        class="justify-start gap-2"
        @select="emit('select')"
    >
        <span class="min-w-0 flex-1 truncate">{{ entry.label }}</span>
    </DropdownMenuItem>
</template>
