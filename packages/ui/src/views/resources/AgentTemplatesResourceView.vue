<script setup lang="ts">
import { computed } from "vue";
import { useRoute } from "vue-router";
import AgentTemplatesPanel from "../../components/settings/AgentTemplatesPanel.vue";
import { resolveResourceLayer, type ResourceLayer } from "../../lib/settingsIa";

/**
 * task-2199 / WUI-033: the resource-area host for agent templates.
 * The settings page keeps runtime thresholds and the default-principal form only.
 */
const props = defineProps<{ layer?: ResourceLayer }>();
const route = useRoute();

const layer = computed(
    () => props.layer ?? resolveResourceLayer("agent-templates", route.query.layer),
);
const panelLayer = computed(() => (layer.value === "INSTANCE" ? "instance" : "user"));
</script>

<template>
    <AgentTemplatesPanel :key="panelLayer" :layer="panelLayer" />
</template>
