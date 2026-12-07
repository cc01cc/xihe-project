<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { bareAtom, useAuthStore } from "@/stores/auth";
import { logger } from "../../../lib/logger";
import { fetchWorkspaceMcpEffective } from "../../../services/workspaceMcp";
import McpBudgetPanel from "../../resources/mcp/McpBudgetPanel.vue";
import { useSessionParticipantsStore } from "../stores/sessionParticipants";

const props = defineProps<{
    sessionId: string;
    workspaceId: string;
}>();

const auth = useAuthStore();
const participantStore = useSessionParticipantsStore();
const serverNames = ref<string[]>([]);

const ownsSession = computed(() =>
    (participantStore.participants ?? []).some(
        (participant) =>
            participant.selfOwned === true &&
            participant.role === "OWNER" &&
            !participant.disabledAt,
    ),
);

/**
 * Mirrors McpBudgetCapService.requireWrite for the session layer. Session ownership is a
 * participant-row fact; MANAGE_SESSION_CONFIG widens the face to non-owner managers. Instance
 * administrator membership alone is not a session-budget grant.
 */
const hasManageSessionConfig = computed(() => {
    const workspace = auth.selfPermissions?.workspaces?.find(
        (entry) => entry.workspaceId === props.workspaceId,
    );
    return (workspace?.permissions ?? []).some(
        (permission) =>
            (!permission.resource || permission.resource === "*") &&
            bareAtom(permission.actionClass) === "MANAGE_SESSION_CONFIG",
    );
});

const canManage = computed(() => ownsSession.value || hasManageSessionConfig.value);

async function loadServerNames(): Promise<void> {
    if (!props.workspaceId) {
        serverNames.value = [];
        return;
    }
    try {
        const tools = await fetchWorkspaceMcpEffective(props.workspaceId);
        serverNames.value = tools.map((tool) => tool.name);
    } catch (cause) {
        serverNames.value = [];
        logger.warn("Failed to load session MCP server names", cause);
    }
}

watch(() => props.workspaceId, loadServerNames, { immediate: true });
onMounted(() => {
    void auth.ensureSelfPermissions();
});
</script>

<template>
    <div data-testid="session-mcp-budget-section" :data-can-manage="String(canManage)">
        <McpBudgetPanel
            layer="session"
            :workspace-id="workspaceId"
            :session-id="sessionId"
            :server-names="serverNames"
            :can-manage="canManage"
        />
    </div>
</template>
