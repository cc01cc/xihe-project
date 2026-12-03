<script setup lang="ts">
import { computed, ref, watch, type Component } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { ArrowLeft, House, Menu as MenuIcon } from "@lucide/vue";
import { GLOBAL_MODULES, globalModule, type GlobalModuleId } from "../lib/globalModules";
import { WORKSPACE_PICKER_PATH } from "../lib/routes";
import { navigateToWorkspacePicker } from "../lib/workspacePickerNavigation";
import {
    Sheet,
    SheetContent,
    SheetDescription,
    SheetHeader,
    SheetTitle,
} from "../components/ui/sheet";

const props = defineProps<{
    moduleId: GlobalModuleId;
}>();

const route = useRoute();
const router = useRouter();
const { t } = useI18n();
const menuOpen = ref(false);

const module = computed(() => globalModule(props.moduleId));
interface MobileMenuModule {
    id: GlobalModuleId;
    labelKey: string;
    icon: Component;
    href: string;
}
const menuItems = computed(() =>
    GLOBAL_MODULES.map((item): MobileMenuModule => ({
        id: item.id,
        labelKey: item.labelKey,
        icon: item.icon,
        href: item.id === "workbench" ? WORKSPACE_PICKER_PATH : item.path,
    })),
);

function goHome(): void {
    navigateToWorkspacePicker(router);
}

function goBack(): void {
    const historyState = router.options.history.state as
        | { back?: string | null }
        | null
        | undefined;
    const previous = historyState?.back ?? null;
    if (typeof previous === "string" && previous.startsWith("/")) {
        router.back();
        return;
    }
    goHome();
}

function navigateTo(item: MobileMenuModule, event: MouseEvent): void {
    if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
    if (event.button !== 0) return;
    event.preventDefault();
    menuOpen.value = false;
    if (item.id === "workbench") {
        goHome();
        return;
    }
    void router.push(item.href);
}

watch(
    () => route.fullPath,
    () => {
        menuOpen.value = false;
    },
);
</script>

<template>
    <header
        data-testid="mobile-module-exits"
        class="hidden shrink-0 items-center gap-1 border-b bg-background px-2 py-2 max-lg:flex"
    >
        <button
            type="button"
            data-testid="mobile-module-back"
            :aria-label="t('common.notFound.backToPrevious')"
            :title="t('common.notFound.backToPrevious')"
            class="inline-flex size-9 shrink-0 items-center justify-center rounded-md text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
            @click="goBack"
        >
            <ArrowLeft class="size-4" aria-hidden="true" />
        </button>

        <p class="min-w-0 flex-1 truncate text-sm font-medium">{{ t(module.labelKey) }}</p>

        <a
            :href="WORKSPACE_PICKER_PATH"
            data-testid="mobile-module-home"
            :aria-label="t('common.notFound.backToWorkbench')"
            class="inline-flex h-9 shrink-0 items-center gap-1.5 rounded-md px-2 text-sm text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
            @click.prevent="goHome"
        >
            <House class="size-4" aria-hidden="true" />
            <span>{{ t("sidebar.workbench") }}</span>
        </a>

        <button
            type="button"
            data-testid="mobile-module-menu"
            :aria-label="t('common.openNavigation')"
            :title="t('common.openNavigation')"
            aria-haspopup="dialog"
            aria-controls="mobile-global-menu"
            :aria-expanded="menuOpen"
            class="inline-flex size-9 shrink-0 items-center justify-center rounded-md text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
            @click="menuOpen = true"
        >
            <MenuIcon class="size-4" aria-hidden="true" />
        </button>
    </header>

    <Sheet :open="menuOpen" @update:open="(open: boolean) => (menuOpen = open)">
        <SheetContent
            id="mobile-global-menu"
            data-testid="mobile-global-menu"
            side="left"
            class="gap-0 p-0"
        >
            <SheetHeader class="border-b pr-12">
                <SheetTitle>{{ t("common.globalNav") }}</SheetTitle>
                <SheetDescription class="sr-only">
                    {{ t("common.globalNav") }}
                </SheetDescription>
            </SheetHeader>
            <nav class="min-h-0 flex-1 overflow-y-auto p-2" :aria-label="t('common.globalNav')">
                <a
                    v-for="item in menuItems"
                    :key="item.id"
                    :href="item.href"
                    :data-testid="`mobile-global-menu-${item.id}`"
                    :aria-current="item.id === moduleId ? 'page' : undefined"
                    class="flex min-h-11 items-center gap-3 rounded-md px-3 text-sm transition-colors hover:bg-accent focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                    :class="
                        item.id === moduleId
                            ? 'bg-accent font-medium text-foreground'
                            : 'text-muted-foreground'
                    "
                    @click="navigateTo(item, $event)"
                >
                    <component :is="item.icon" class="size-4 shrink-0" aria-hidden="true" />
                    <span class="truncate">{{ t(item.labelKey) }}</span>
                </a>
            </nav>
        </SheetContent>
    </Sheet>
</template>
