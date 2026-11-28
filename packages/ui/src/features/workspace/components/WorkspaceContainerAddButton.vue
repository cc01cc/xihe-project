<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Plus } from "@lucide/vue";
import {
    DropdownMenu,
    DropdownMenuContent,
    DropdownMenuTrigger,
} from "../../../components/ui/dropdown-menu";
import DockPanelMenuItem from "./DockPanelMenuItem.vue";
import type { DockMenuItem } from "./workspaceDockTabs";

/**
 * 容器页签行「+」的**唯一**实现（task-140 / D-1907 rev7「两容器 + 对等」）。
 *
 * <p>rev7 的判据是「两个容器的 + 弹出**同一组**组件」，因此两个入口不能各写一份菜单：
 * 一份改了口径另一份不知道，就是今天「主栏 + 新建会话、右栏 + 重开面板」的成因。
 * 这里只做三件事 —— 触发按钮、菜单原语、项的选中态投影；**点哪个组件、落到哪个容器、
 * 布局怎么写，全部由调用方决定**（主栏与右栏各自 emit `select` 给自己的 writer）。</p>
 *
 * <p><b>为什么是 reka 原语而不是手搓</b>：`role=menu` / `menuitemcheckbox`、Esc 关闭、
 * 上下键 roving focus、点外部关闭都由栈内 vendor 的 `components/ui/dropdown-menu`
 * （shadcn-vue on reka-ui）提供，手搓版本正是本轮要替换掉的东西。</p>
 *
 * <p><b>单例项用 `aria-checked`</b>（Lead 2026-11-20 裁定，task-1468 收窄到单例）⇒
 * **单例**项类型是 `DropdownMenuCheckboxItem`（自动 `role=menuitemcheckbox` + `aria-checked`）；
 * 多例项（文件 / 代码 / 变更）没有单一开关态，用普通 `menuitem`。
 * 状态真源在调用方（`entry.checked` 只读投影）：**不接 `update:model-value`**，
 * 否则菜单自己记第二份真源。菜单项不再显示「已打开」文案，勾选本身即状态。</p>
 *
 * <p><b>testid 契约</b>：触发按钮恒为 `workspace-container-plus-<containerId>`
 * （`task155-main-overflow` 与既有 66+ 消费点按它定位）；菜单与项由调用方给，
 * 右栏沿用 `dock-reopen-menu` / `dock-reopen-item-<id>` 不改名（无收益漂移）。
 * 菜单内容经 `DropdownMenuPortal` 落到 body ⇒ 单测要查 `document`，不能 `wrapper.get`。</p>
 */
const props = withDefaults(
    defineProps<{
        containerId: "main" | "right";
        entries: DockMenuItem[];
        disabled?: boolean;
    }>(),
    { disabled: false },
);

const emit = defineEmits<{
    /** 选中某个组件。开/关/聚焦/换容器的语义归调用方（单一 writer）。 */
    select: [id: string];
}>();

const { t } = useI18n();
</script>

<template>
    <DropdownMenu>
        <DropdownMenuTrigger as-child>
            <button
                type="button"
                :data-testid="`workspace-container-plus-${props.containerId}`"
                class="inline-flex min-h-7 min-w-7 shrink-0 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:pointer-events-none disabled:opacity-50"
                :aria-label="t('workspace.containerPlusNew')"
                :title="t('workspace.containerPlusNew')"
                :disabled="props.disabled"
            >
                <Plus class="size-3.5" aria-hidden="true" />
            </button>
        </DropdownMenuTrigger>
        <DropdownMenuContent
            align="end"
            :data-testid="`workspace-container-add-menu-${props.containerId}`"
            class="w-44"
        >
            <DockPanelMenuItem
                v-for="entry in props.entries"
                :key="entry.id"
                :entry="entry"
                @select="emit('select', entry.id)"
            />
        </DropdownMenuContent>
    </DropdownMenu>
</template>
