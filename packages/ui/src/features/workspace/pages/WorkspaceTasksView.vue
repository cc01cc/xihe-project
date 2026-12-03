<script setup lang="ts">
import { computed } from "vue";
import { useRoute } from "vue-router";
import WorkspaceTaskPanel from "../components/WorkspaceTaskPanel.vue";
import { focusIdFor, parseFocusTarget } from "../../../lib/entityRoutes";

const route = useRoute();
const workspaceId = computed(() => String(route.params.workspaceId ?? ""));
const taskId = computed(() => focusIdFor(parseFocusTarget(route.query), "task"));
</script>

<template>
    <div class="flex min-h-0 flex-1 flex-col p-6" data-testid="workspace-tasks-page">
        <WorkspaceTaskPanel :workspace-id="workspaceId" mode="workspace" :task-id="taskId" />
    </div>
</template>
