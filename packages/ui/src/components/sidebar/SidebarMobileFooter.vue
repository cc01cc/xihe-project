<script setup lang="ts">
import { useRuntimeT, useT } from "@/i18n/useT";
import { CircleUser, LogOut, PanelLeftClose } from "@lucide/vue";

type MobileModule = {
    id: string;
    href: string;
    icon: unknown;
    labelKey: string;
};

defineProps<{
    modules: MobileModule[];
    open: boolean;
    userName: string;
}>();

const emit = defineEmits<{
    navigate: [module: MobileModule];
    toggle: [];
    logout: [];
}>();

const t = useT();
const runtimeT = useRuntimeT();
</script>

<template>
    <div
        class="max-h-[55dvh] shrink-0 space-y-1 overflow-y-auto border-t border-sidebar-border px-3 py-3"
    >
        <nav class="space-y-1" :aria-label="t('workspacePicker.linksTitle')">
            <a
                v-for="item in modules"
                :key="item.id"
                :href="item.href"
                :data-testid="`sidebar-global-${item.id}`"
                class="flex min-h-11 w-full items-center gap-2 rounded-lg px-3 text-sm text-sidebar-foreground transition-colors hover:bg-sidebar-accent focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                @click.prevent="emit('navigate', item)"
            >
                <component :is="item.icon" class="size-4" aria-hidden="true" />
                {{ runtimeT(item.labelKey) }}
            </a>
        </nav>
        <button
            data-testid="sidebar-close"
            :aria-expanded="open"
            class="w-full flex items-center gap-2 px-3 py-2 rounded-lg text-sm text-sidebar-foreground hover:bg-sidebar-accent transition-colors"
            @click="emit('toggle')"
        >
            <PanelLeftClose class="size-4" aria-hidden="true" />
            {{ t("sidebar.collapse") }}
        </button>
        <div class="flex items-center gap-2 px-3 py-2 text-sm text-sidebar-foreground/70">
            <CircleUser class="size-4" aria-hidden="true" />
            <span class="truncate">{{ userName }}</span>
        </div>
        <button
            data-testid="sidebar-logout"
            class="w-full flex items-center gap-2 px-3 py-2 rounded-lg text-sm text-sidebar-foreground hover:bg-sidebar-accent transition-colors"
            @click="emit('logout')"
        >
            <LogOut class="size-4" aria-hidden="true" />
            {{ t("sidebar.logout") }}
        </button>
    </div>
</template>
