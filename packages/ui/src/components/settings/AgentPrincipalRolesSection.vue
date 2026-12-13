<script setup lang="ts">
import { useT } from "@/i18n/useT";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { type AgentRoleBinding } from "../../composables/api";
import { type ErrorPresentation } from "../../lib/errorMessages";
import { Badge } from "../ui/badge";
import { Button } from "../ui/button";
import { Switch } from "../ui/switch";
import AgentPrincipalPermissionPath from "./AgentPrincipalPermissionPath.vue";
import ErrorBlock from "./AgentPrincipalDetailErrorBlock.vue";

const K = "agentPrincipalDetail." as const;
const ROLES_BIND_HREF = "/settings/presets";

defineProps<{
    workspaceId?: string | null;
    execToggle: boolean;
    execGranted: boolean;
    execSwitchDisabled: boolean;
    execToggleEditable: boolean;
    execBusy: boolean;
    execError: ErrorPresentation | null;
    rolesLoading: boolean;
    rolesError: ErrorPresentation | null;
    rolesPrincipalMissing: boolean;
    roles: AgentRoleBinding[] | null;
    skillsPrincipal: boolean;
}>();

const emit = defineEmits<{
    openSkills: [];
    retryRoles: [];
    setExecGrant: [enabled: boolean];
}>();

const t = useT();
</script>

<template>
    <section data-testid="apd-capabilities" class="space-y-2">
        <h3 class="text-sm font-medium text-muted-foreground">
            {{ t(`${K}sectionCapabilities`) }}
        </h3>
        <AgentPrincipalPermissionPath
            v-bind="{
                workspaceId,
                execToggle,
                execGranted,
                rolesLoading,
                rolesError,
                roles,
            }"
        />
        <div class="flex flex-wrap items-center gap-2">
            <Button
                type="button"
                variant="outline"
                size="sm"
                data-testid="apd-skills-open"
                :disabled="!skillsPrincipal"
                @click="emit('openSkills')"
            >
                {{ t("orgMembers.agentAbilitySkills") }}
            </Button>
            <a
                :href="ROLES_BIND_HREF"
                class="text-xs text-primary underline underline-offset-2"
                data-testid="apd-presets-link"
            >
                {{ t("settings.presetsTitle") }}
            </a>
        </div>
        <p v-if="rolesLoading" class="flex items-center gap-2 text-sm text-muted-foreground">
            <LoaderCircle class="size-3.5" aria-hidden="true" />
            {{ t(`${K}rolesLoading`) }}
        </p>
        <template v-else-if="rolesError">
            <p
                v-if="rolesPrincipalMissing"
                class="text-sm text-muted-foreground"
                data-testid="apd-roles-empty"
            >
                {{ t(`${K}rolesNotBound`) }}
            </p>
            <ErrorBlock v-else :presentation="rolesError" testid="apd-roles-error" />
            <div class="flex items-center gap-2">
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="apd-roles-retry"
                    :disabled="rolesLoading"
                    @click="emit('retryRoles')"
                >
                    {{ t(`${K}retry`) }}
                </Button>
                <a
                    v-if="rolesPrincipalMissing"
                    :href="ROLES_BIND_HREF"
                    class="text-xs text-primary underline underline-offset-2"
                    data-testid="apd-roles-bind"
                >
                    {{ t(`${K}rolesBindCta`) }}
                </a>
            </div>
        </template>
        <p
            v-else-if="!roles || roles.length === 0"
            class="text-sm text-muted-foreground"
            data-testid="apd-roles-none"
        >
            {{ t(`${K}rolesEmpty`) }}
        </p>
        <ul v-else class="space-y-2">
            <li
                v-for="role in roles"
                :key="role.bindingId"
                class="rounded-md border border-border px-3 py-2 text-sm"
                :data-testid="'apd-role-' + role.bindingId"
            >
                <div class="flex items-center gap-2">
                    <span class="font-medium">{{ role.displayName ?? role.name }}</span>
                    <Badge v-if="role.isSystem" variant="outline">
                        {{ t(`${K}roleSystem`) }}
                    </Badge>
                </div>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{
                        t(`${K}rolesAtoms`, {
                            atoms: role.atomSummary.join(" / "),
                            count: role.atomCount,
                        })
                    }}
                </p>
            </li>
        </ul>
        <div v-if="execToggle" class="space-y-2 border-t border-border pt-2" data-testid="apd-exec">
            <h4 class="text-sm font-medium text-muted-foreground">
                {{ t(`${K}sectionExec`) }}
            </h4>
            <p class="text-xs leading-5 text-muted-foreground">
                {{ t(`${K}execHint`) }}
            </p>
            <div class="flex flex-wrap items-center gap-2">
                <Switch
                    :model-value="execGranted"
                    :disabled="execSwitchDisabled"
                    data-testid="apd-exec-switch"
                    :aria-label="t(`${K}execToggleLabel`)"
                    @update:model-value="emit('setExecGrant', $event)"
                />
                <span class="text-sm">{{ t(`${K}execToggleLabel`) }}</span>
                <span
                    v-if="!execToggleEditable"
                    class="text-xs text-muted-foreground"
                    data-testid="apd-exec-denied"
                >
                    {{ t(`${K}execRequiresAtom`) }}
                </span>
                <span
                    v-else-if="execBusy"
                    class="text-xs text-muted-foreground"
                    data-testid="apd-exec-saving"
                >
                    {{ t(`${K}saving`) }}
                </span>
            </div>
            <ErrorBlock v-if="execError" :presentation="execError" testid="apd-exec-error" />
        </div>
    </section>
</template>
