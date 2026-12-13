<script setup lang="ts">
import { computed, type Component } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import {
    BookOpen,
    Circle,
    FileText,
    KeyRound,
    LayoutTemplate,
    NotebookPen,
    Plug,
    Sparkles,
    Wrench,
} from "@lucide/vue";
import { Badge } from "../../../components/ui/badge";
import {
    SidebarGroupLabel,
    SidebarMenu,
    SidebarMenuButton,
    SidebarMenuItem,
} from "../../../components/ui/sidebar";
import {
    RESOURCE_NAV_GROUPS,
    type ResourceNavGroupId,
    type ResourceNavItem,
} from "../../../lib/settingsIa";

/**
 * The resource-area navigation must not render available
 * entries with the same disabled-looking treatment as backend gaps.
 *
 * <p>The available entry keeps the normal foreground contrast and hover
 * surface. A gap remains reachable (its explanation page is honest), but it is
 * explicitly marked by the dashed "unavailable" badge and only uses the
 * secondary foreground tone. A read failure is not inferred here: it belongs to
 * the page's own error surface, which already renders a retry path.</p>
 */
const props = defineProps<{
    groupLabelKey: string;
    items: ResourceNavItem[];
    activeId?: string;
}>();

const t = useT();
const runtimeT = useRuntimeT();

const RESOURCE_ICONS: Record<string, Component> = {
    mcp: Plug,
    credentials: KeyRound,
    skills: Sparkles,
    scratchpad: NotebookPen,
    knowledge: BookOpen,
    "tool-descriptors": Wrench,
    "tool-faces": Wrench,
    "model-templates": FileText,
    "agent-templates": LayoutTemplate,
};

function iconFor(id: string): Component {
    return RESOURCE_ICONS[id] ?? Circle;
}

function hasGap(item: ResourceNavItem): boolean {
    return (item.gaps ?? []).length > 0;
}

const groups = computed(() =>
    RESOURCE_NAV_GROUPS.map((group) => {
        const groupItems = props.items.filter(
            (item) => (item.navGroup ?? "resources") === group.id,
        );
        return {
            id: group.id as ResourceNavGroupId,
            labelKey: group.id === "resources" ? props.groupLabelKey : group.labelKey,
            items: groupItems,
        };
    }).filter((group) => group.items.length > 0),
);

function gapTitle(item: ResourceNavItem): string {
    const badge = t("settings.ia.backendGapBadgeGeneric");
    const note = item.gapNoteKey ? t(item.gapNoteKey) : "";
    return note ? `${badge} · ${note}` : badge;
}
</script>

<template>
    <div data-testid="resources-nav" class="mt-1 space-y-1">
        <div
            v-for="group in groups"
            :key="group.id"
            :data-testid="`resources-nav-group-${group.id}`"
            class="mt-1"
        >
            <SidebarGroupLabel
                as="p"
                class="h-auto px-0 pb-1 pl-4 pr-2 pt-2 text-xs font-medium text-muted-foreground"
            >
                {{ runtimeT(group.labelKey) }}
                <span
                    :data-testid="`resources-nav-count-${group.id}`"
                    class="ml-1.5 shrink-0 text-xs font-normal text-muted-foreground"
                    >{{ group.items.length }}</span
                >
            </SidebarGroupLabel>
            <SidebarMenu class="gap-1">
                <SidebarMenuItem v-for="item in group.items" :key="item.id">
                    <SidebarMenuButton
                        v-if="item.path"
                        as-child
                        :is-active="props.activeId === item.id"
                        class="flex min-h-[32px] items-center gap-2 truncate rounded-md border-l-2 border-l-transparent py-1.5 pl-6 pr-2 text-sm"
                    >
                        <router-link
                            :to="item.path"
                            :data-testid="'settings-nav-resource-' + item.id"
                            :data-gap-codes="(item.gaps ?? []).join(',') || undefined"
                            :title="hasGap(item) ? gapTitle(item) : undefined"
                            :class="[
                                'flex min-w-0 items-center gap-2',
                                hasGap(item)
                                    ? 'text-muted-foreground hover:text-foreground'
                                    : 'font-medium text-foreground hover:text-foreground',
                            ]"
                        >
                            <component
                                :is="iconFor(item.id)"
                                class="size-4 shrink-0"
                                :class="hasGap(item) ? 'text-muted-foreground' : 'text-foreground'"
                                aria-hidden="true"
                            />
                            <span class="min-w-0 flex-1 truncate">{{ t(item.labelKey) }}</span>
                            <Badge
                                v-if="hasGap(item)"
                                variant="outline"
                                class="shrink-0 border-dashed text-xs text-muted-foreground"
                            >
                                {{ t("settings.ia.backendGapBadgeGeneric") }}
                            </Badge>
                        </router-link>
                    </SidebarMenuButton>
                </SidebarMenuItem>
            </SidebarMenu>
        </div>
    </div>
</template>
