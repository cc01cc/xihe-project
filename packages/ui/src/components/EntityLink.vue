<script setup lang="ts">
import { computed } from "vue";
import { entityRoute, type EntityRef } from "../lib/entityRoutes";

const props = defineProps<{
    refValue: EntityRef;
}>();

const href = computed(() => entityRoute(props.refValue));
</script>

<template>
    <a v-if="href" :href="href" class="underline-offset-4 hover:underline" data-entity-link
        ><slot
    /></a>
    <span v-else class="text-muted-foreground"><slot /></span>
</template>
