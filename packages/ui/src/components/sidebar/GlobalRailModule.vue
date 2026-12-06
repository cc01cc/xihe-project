<script setup lang="ts">
import { useI18n } from "vue-i18n";
import type { GlobalModuleDef } from "../../lib/globalModules";
import { useSecurityNotices } from "../../features/notifications/useSecurityNotices";
import { SidebarMenuBadge, SidebarMenuButton, SidebarMenuItem } from "../ui/sidebar";

/**
 * GlobalRail 的一个模块行。
 *
 * <p>拆成独立组件是为了**一处实现、两处使用**（`SidebarContent` 里的顶部模块与
 * `SidebarFooter` 里的「设置」）—— 复制一份标记语言就等于两份可各自演化的交互（aria 属性、
 * 间距迟早分叉）。</p>
 *
 * <p><b>没有子项下拉</b>（`task-1443`，用户 2026-11-28 裁定「子项箭头没意义，设置也一样」）：
 * 整行按钮直接导航到模块落地页，模块内的子面在模块页里自己选。原先的 `ChevronRight` 触发器、
 * `DropdownMenuContent` 子项列表与点击/键盘打开通道一并删除；二级菜单数据
 * （`globalModules` 的 `items`）保留为页面内导航的 SSOT 投影，不在这条 rail 上渲染。</p>
 */
defineProps<{
    module: GlobalModuleDef;
    /** 本模块是否处于激活态（父组件按 `basePath` 前缀判定后传入）。 */
    active: boolean;
}>();

const emit = defineEmits<{
    navigate: [path: string];
}>();

const { t } = useI18n();

/**
 * task-2070 / D-2005：认证主体安全访问通知的入口徽标。
 *
 * <p>只挂在既有消息模块上，不加第二个侧栏按钮；计数取服务端 `unreadCount`，
 * 页面与入口共用同一个读模型，不各拉一条。非消息模块的用户看不到这条徽标，
 * 也不会因此多一次请求。</p>
 */
const { unreadCount } = useSecurityNotices();
</script>

<template>
    <SidebarMenuItem>
        <!--
            task-30（ui-2 自审 batch-1，四页复现的 P0）：折叠态（`collapsible=icon`）下标签
            `<span>` 是 `display:none` ⇒ 这一排 28×28 的 icon-only 按钮**没有可访问名**
            （`readings/verify.json` 的 `ariaSnapshot` 五个全是 `- button`，WCAG 4.1.2
            Name/Role/Value 判红）。按钮名字直接复用 `module.labelKey`（与可见标签同源，
            **不新增 i18n 键**）；折叠/展开两态同值 —— 展开态不会重复朗读
            （`aria-label` 覆盖子树文本，只出一个名字）。
        -->
        <SidebarMenuButton
            :data-testid="`global-rail-module-${module.id}`"
            :is-active="active"
            :aria-current="active ? 'page' : undefined"
            :aria-label="t(module.labelKey)"
            :tooltip="t(module.labelKey)"
            class="min-w-0 flex-1 basis-0 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-sidebar-ring data-[active=true]:bg-sidebar-accent data-[active=true]:text-sidebar-accent-foreground data-[active=true]:font-medium"
            @click="emit('navigate', module.path)"
        >
            <component :is="module.icon" class="size-4 shrink-0" aria-hidden="true" />
            <span class="truncate group-data-[collapsible=icon]:hidden">{{
                t(module.labelKey)
            }}</span>
            <SidebarMenuBadge
                v-if="module.id === 'notifications' && unreadCount > 0"
                data-testid="global-rail-notifications-badge"
                >{{ unreadCount }}</SidebarMenuBadge
            >
        </SidebarMenuButton>
    </SidebarMenuItem>
</template>
