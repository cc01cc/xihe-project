<script setup lang="ts">
import { computed, type Component } from "vue";
import { useI18n } from "vue-i18n";
import { BookOpen, Bot, Circle, KeyRound, NotebookPen, Plug, Sparkles, Wrench } from "@lucide/vue";
import { Badge } from "../ui/badge";
import { SidebarGroupLabel, SidebarMenu, SidebarMenuButton, SidebarMenuItem } from "../ui/sidebar";
import { RESOURCE_NAV_GROUPS, type ResourceNavItem } from "../../lib/settingsIa";

const { t } = useI18n();

const props = defineProps<{
    /** 未声明 `navGroup` 的条目落到这一组（当前调用方传「资源」）。 */
    groupLabelKey: string;
    items: ResourceNavItem[];
    /**
     * PLAN-0772 M2：资源模块里「当前在看的资源」。设置区侧栏不传（那里资源组已整体搬走，
     * 由 `ResourcesLayout` 独占），资源模块传 `meta.resourceId` ⇒ 选中行拿 vendor 的
     * `data-active` 样式与 `aria-current`。
     */
    activeId?: string;
}>();

/**
 * task-1494：左栏按 `navGroup` 分组渲染（「工具」在「资源」之前）。
 *
 * <p>用户裁定「MCP 不是一级资源，它属于工具」；阶段一「工具」组里只有 MCP，
 * 内置/浏览器两个工具面还没有资源实体与页面（设计 §6），不预埋空壳条目。
 * 分组顺序与标签的唯一来源是 `RESOURCE_NAV_GROUPS`，组件内不再写第二份。</p>
 */
const groups = computed(() =>
    RESOURCE_NAV_GROUPS.map((group) => {
        const groupItems = props.items.filter(
            (item) => (item.navGroup ?? "resources") === group.id,
        );
        return {
            id: group.id,
            labelKey: group.id === "resources" ? props.groupLabelKey : group.labelKey,
            items: groupItems,
            gaps: groupItems.filter((item) => (item.gaps ?? []).length > 0),
        };
    }).filter((group) => group.items.length > 0),
);

/**
 * D7（PLAN-0752，用户 2026-11-10）：后端没实现的资源**留位、不隐藏**；
 * P0-N-09（settings-ui-issue-inventory）：缺口项**不得与真链接同形**。
 *
 * <p>缺口资源现在也有可读解释页，因此缺口项必须是 router-link，而不是不可点的死行；
 * 「暂不可用」仍由虚线徽标、组级 hint 与 title 表达。这样左栏每条登记过的资源面
 * 都能点击到达，不再留下只能手输 URL 的死页。</p>
 *
 * <p>task-175：视觉层级与 SettingsSidebar 对齐 —— 组标签 12px / 条目 pl-6 三级缩进 /
 * 选中指示条 / 条目图标（skill A13）；缺口徽标与组级 hint 提至 12px（DEV-011 辅助字阶）。</p>
 */
/** task-175：资源条目图标；未知 id 回落 Circle。 */
const RESOURCE_ICONS: Record<string, Component> = {
    agents: Bot,
    mcp: Plug,
    credentials: KeyRound,
    skills: Sparkles,
    scratchpad: NotebookPen,
    knowledge: BookOpen,
    // task-1566：内置工具入口（资源页「工具」组）；与 ToolFacesView 页内用的是同一个图标。
    "tool-descriptors": Wrench,
    "tool-faces": Wrench,
};

function iconFor(id: string): Component {
    return RESOURCE_ICONS[id] ?? Circle;
}

function gapTitle(item: ResourceNavItem): string {
    // task-509（T-02）：徽标只说「暂不可用」，**不再插值缺口编号**（G3/G4 是内部编号，
    // 用户读到的是实现进度）。编号仍留在渲染处的 `data-gap-codes` 属性上供调试与 e2e。
    const badge = t("settings.ia.backendGapBadgeGeneric");
    const note = item.gapNoteKey ? t(item.gapNoteKey) : "";
    return note ? badge + " · " + note : badge;
}
</script>

<template>
    <div data-testid="settings-nav-resource-group" class="mt-1 space-y-1">
        <div
            v-for="group in groups"
            :key="group.id"
            :data-testid="`settings-nav-group-${group.id}`"
            class="mt-1"
        >
            <SidebarGroupLabel
                as="p"
                class="h-auto px-0 pb-1 pl-4 pr-2 pt-2 text-xs font-medium text-muted-foreground"
            >
                {{ t(group.labelKey) }}
                <!--
                    task-293（T2.1）：组标签右侧的条目计数徽标 —— 稿面 S1 一直画着「资源 5」，代码此前没渲染，
                    于是稿在替产品承诺一个不存在的读数（同 `D-1053` 那族：稿面/页面对不上时，缺的那半句必须补上）。
                    计数把缺口项也算进去（「可见条目数」，与 SettingsSidebar 同口径）。
                -->
                <!--
                    task-140：计数徽标原为 `text-muted-foreground/70`（单层 color alpha .7），实测浅 2.747 /
                    深 4.236 —— **两侧都不达 4.5**；修法 = 去掉 `/70` 这一层（实色 muted-foreground
                    实测浅 4.816 / 深 7.663）。
                -->
                <span
                    :data-testid="`resources-nav-count-${group.id}`"
                    class="ml-1.5 shrink-0 text-xs font-normal text-muted-foreground"
                    >{{ group.items.length }}</span
                >
            </SidebarGroupLabel>
            <SidebarMenu class="gap-1">
                <SidebarMenuItem v-for="item in group.items" :key="item.id">
                    <!-- PLAN-0762 T3.1：真链接走 `SidebarMenuButton as-child` + router-link —— 语义与
                         样式仍由条目自己决定（class 落在被克隆的 `<a>` 上），组件族只提供 hover/选中/
                         `data-active` 约定。**不传 `tooltip`**：两层 asChild 会让 `TooltipTrigger` 的
                         `data-slot` 顶掉 `sidebar-menu-button`（实测见 SettingsSidebar 模板注释）。 -->
                    <SidebarMenuButton
                        v-if="item.path"
                        as-child
                        :is-active="props.activeId === item.id"
                        class="flex min-h-[32px] items-center gap-2 truncate rounded-md border-l-2 border-l-transparent py-1.5 pl-6 pr-2 text-sm text-muted-foreground hover:bg-muted/60 hover:text-foreground"
                    >
                        <router-link
                            :to="item.path"
                            :data-testid="'settings-nav-resource-' + item.id"
                            :data-gap-codes="(item.gaps ?? []).join(',') || undefined"
                            :title="(item.gaps ?? []).length > 0 ? gapTitle(item) : undefined"
                        >
                            <component
                                :is="iconFor(item.id)"
                                class="size-4 shrink-0"
                                aria-hidden="true"
                            />
                            <span class="min-w-0 flex-1 truncate">{{ t(item.labelKey) }}</span>
                            <Badge
                                v-if="(item.gaps ?? []).length > 0"
                                variant="outline"
                                class="shrink-0 border-dashed text-xs text-muted-foreground"
                            >
                                {{ t("settings.ia.backendGapBadgeGeneric") }}
                            </Badge>
                        </router-link>
                    </SidebarMenuButton>
                    <!-- 没有 path 的条目才走不可点分支；当前资源清单不应命中。
                         N-09 要求「禁用光标 + title 可达」⇒ 必须把 vendor 的
                         `aria-disabled:pointer-events-none` 顶回 `auto`（twMerge 同一 variant 组后写者胜），
                         否则 title 提示在缺口项上永远弹不出来。
                         **禁用观感不靠整行 `opacity`，也不靠前景 alpha**：vendor 的 `aria-disabled:opacity-50`
                         和 `text-muted-foreground/85` 都会把正文对比压到 4.5:1 以下。这里用
                         `aria-disabled:opacity-100` 顶掉整行透明度，颜色使用实色 `text-muted-foreground`；
                         禁用语义交给 `cursor-not-allowed`、`aria-disabled`、虚线「暂不可用」徽标与 title
                         长说明。**同时必须一并顶掉 vendor 的
                         `hover:bg-sidebar-accent` / `hover:text-sidebar-accent-foreground`**：整行 opacity 撤掉后，这两个
                         hover 会以全强度出现，缺口项反而比可点条目更「亮」（实测悬停底色 0.94，可点条目 0.93/0.6）。
                         顶成 `hover:bg-transparent hover:text-muted-foreground` ⇒ 悬停外观零变化，反差交给可点条目。 -->
                    <SidebarMenuButton
                        v-else
                        as="div"
                        :data-testid="'settings-nav-resource-gap-' + item.id"
                        :data-gap-codes="(item.gaps ?? []).join(',')"
                        :title="gapTitle(item)"
                        aria-disabled="true"
                        class="flex min-h-[32px] w-full cursor-not-allowed select-none items-center gap-2 rounded-md py-1.5 pl-6 pr-2 text-left text-sm text-muted-foreground hover:bg-transparent hover:text-muted-foreground aria-disabled:pointer-events-auto aria-disabled:opacity-100"
                    >
                        <component
                            :is="iconFor(item.id)"
                            class="size-4 shrink-0"
                            aria-hidden="true"
                        />
                        <span
                            :data-testid="`settings-nav-resource-gap-label-${item.id}`"
                            class="min-w-0 flex-1 truncate"
                            >{{ t(item.labelKey) }}</span
                        >
                        <Badge
                            variant="outline"
                            class="shrink-0 border-dashed text-xs text-muted-foreground"
                        >
                            {{ t("settings.ia.backendGapBadgeGeneric") }}
                        </Badge>
                    </SidebarMenuButton>
                </SidebarMenuItem>
            </SidebarMenu>
            <p
                v-if="group.gaps.length"
                data-testid="settings-nav-gap-hint"
                class="mt-1 px-2 pl-6 text-xs leading-relaxed text-muted-foreground"
            >
                {{ t("settings.ia.backendGapHint") }}
            </p>
        </div>
    </div>
</template>
