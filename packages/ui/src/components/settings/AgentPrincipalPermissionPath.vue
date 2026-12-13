<script setup lang="ts">
import { computed } from "vue";
import { useT } from "@/i18n/useT";
import type { AgentRoleBinding } from "../../composables/api";

const props = defineProps<{
    workspaceId?: string | null;
    execToggle?: boolean;
    execGranted: boolean;
    rolesLoading: boolean;
    rolesError?: unknown;
    roles: AgentRoleBinding[] | null;
}>();

const K = "agentPrincipalDetail." as const;
const t = useT();

const presetSummary = computed(() => {
    if (props.rolesLoading) return t(`${K}rolesLoading`);
    if (props.rolesError) return t(`${K}rolesLoadFailed`);
    if (!props.roles || props.roles.length === 0) return t(`${K}rolesEmpty`);
    return props.roles.map((role) => role.displayName ?? role.name).join(" / ");
});

const contextLabel = computed(() =>
    props.workspaceId
        ? t(`${K}permissionPathWorkspaceValue`, { workspaceId: props.workspaceId })
        : t(`${K}permissionPathInstanceValue`),
);

const execLabel = computed(() => {
    if (!props.execToggle) return t(`${K}permissionPathExecNotShown`);
    if (props.rolesLoading) return t(`${K}rolesLoading`);
    return props.execGranted
        ? t(`${K}permissionPathExecGranted`)
        : t(`${K}permissionPathExecMissing`);
});
</script>

<template>
    <p class="text-xs leading-5 text-muted-foreground">
        {{ t(`${K}authorizationVocabulary`) }}
    </p>
    <dl
        class="grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 rounded-md border border-border px-3 py-2 text-xs"
        data-testid="apd-permission-path"
    >
        <dt class="text-muted-foreground">{{ t(`${K}permissionPathContext`) }}</dt>
        <dd class="min-w-0 break-all" data-testid="apd-permission-path-context">
            {{ contextLabel }}
        </dd>
        <dt class="text-muted-foreground">{{ t(`${K}permissionPathPreset`) }}</dt>
        <dd class="min-w-0 break-words" data-testid="apd-permission-path-preset">
            {{ presetSummary }}
        </dd>
        <dt class="text-muted-foreground">{{ t(`${K}permissionPathExec`) }}</dt>
        <dd class="min-w-0 break-words" data-testid="apd-permission-path-exec">
            {{ execLabel }}
        </dd>
        <dt class="text-muted-foreground">
            {{ t(`${K}permissionPathEffective`) }}
        </dt>
        <dd class="min-w-0 text-muted-foreground">
            {{ t(`${K}permissionPathEffectiveHint`) }}
        </dd>
    </dl>
    <p class="text-xs leading-5 text-muted-foreground">
        {{ t(`${K}rolesHelp`) }}
    </p>
</template>
