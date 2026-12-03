<script setup lang="ts">
import { computed, getCurrentInstance, useAttrs } from "vue";
import type { Router } from "vue-router";
import { entityRoute, type EntityRef } from "../lib/entityRoutes";

const props = defineProps<{
    refValue: EntityRef;
}>();

const href = computed(() => entityRoute(props.refValue));
const router =
    (getCurrentInstance()?.appContext.config.globalProperties.$router as Router | undefined) ??
    null;
const attrs = useAttrs();

function navigate(event: MouseEvent): void {
    if (
        !href.value ||
        router === null ||
        event.defaultPrevented ||
        event.button !== 0 ||
        event.metaKey ||
        event.ctrlKey ||
        event.shiftKey ||
        event.altKey ||
        (typeof attrs.target === "string" && attrs.target !== "_self") ||
        attrs.download !== undefined
    ) {
        return;
    }
    event.preventDefault();
    void router.push(href.value);
}
</script>

<template>
    <a
        v-if="href"
        :href="href"
        class="underline-offset-4 hover:underline"
        data-entity-link
        @click="navigate"
        ><slot
    /></a>
    <span v-else class="text-muted-foreground"><slot /></span>
</template>
