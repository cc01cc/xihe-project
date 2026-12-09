<script setup lang="ts">
/**
 * Product host for the read-only UI component catalog (`/components`).
 *
 * The inventory, previews and filters are the existing dev catalog implementation
 * (`src/preview/catalog/`); this view adds the product chrome only: i18n copy and a page
 * shell. It must never grow a second catalog projection or editing controls.
 *
 * Entry: Settings navigation, instance section → `/components`. This page is not a global
 * rail module.
 */
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { ArrowLeft } from "@lucide/vue";
import ComponentCatalogApp from "../../preview/catalog/ComponentCatalogApp.vue";

const { t } = useI18n();
const router = useRouter();

function goBack(): void {
    void router.push("/workbench");
}
</script>

<template>
    <div data-testid="components-catalog-page" class="flex min-h-svh flex-col bg-background">
        <header class="border-b border-border px-4 py-3 sm:px-6">
            <div class="mx-auto flex w-full max-w-[1840px] flex-wrap items-center gap-3">
                <button
                    type="button"
                    data-testid="components-catalog-back"
                    class="inline-flex items-center gap-1.5 rounded-md px-2 py-1 text-sm text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                    @click="goBack"
                >
                    <ArrowLeft class="size-4" aria-hidden="true" />
                    {{ t("catalog.backToWorkbench") }}
                </button>
                <p class="text-xs text-muted-foreground">
                    {{ t("catalog.readOnlyHint") }}
                </p>
            </div>
        </header>
        <main id="main-content" tabindex="-1" class="min-h-0 flex-1">
            <ComponentCatalogApp />
        </main>
    </div>
</template>
