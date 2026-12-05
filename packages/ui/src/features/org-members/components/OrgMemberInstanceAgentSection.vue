<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import {
    api,
    ApiError,
    type AgentPrincipalSummary,
    type ApiOrgUnitMember,
} from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { useInstanceWriteGate } from "../../../composables/useInstanceWriteGate";
import InstanceAgentSkillsDialog from "../../../components/resources/InstanceAgentSkillsDialog.vue";
import AgentPrincipalDetailDrawer, {
    type AgentPrincipalDetail,
} from "../../../components/settings/AgentPrincipalDetailDrawer.vue";
import { Button } from "../../../components/ui/button";

/**
 * One Agent principal inside the organization-member detail.
 *
 * <p>All Agent principals are organization members. Their provenance is `origin` (`USER` or
 * `SYSTEM_PRESET`); there is no second list or instance-only write prefix. Details and document
 * writes always use the same subject route, while skill binding keeps its existing subject-level
 * endpoint.</p>
 */
const props = defineProps<{ member: ApiOrgUnitMember }>();

const { t } = useI18n();
const { state: skillsGateState, retry: retrySkillsGate } =
    useInstanceWriteGate("MANAGE_AGENT_PRINCIPALS");

type SectionState = "loading" | "ready" | "missing" | "failed";

const principalRow = ref<AgentPrincipalSummary | null>(null);
const sectionState = ref<SectionState>("loading");
const loadError = ref("");
const detailOpen = ref(false);
const skillsOpen = ref(false);

function isPrincipalNotFound(cause: unknown): boolean {
    return cause instanceof ApiError && cause.problem.code === "AGENT_PRINCIPAL_NOT_FOUND";
}

async function loadAgent(): Promise<void> {
    const member = props.member;
    if (member.memberKind !== "agent_principal") return;
    sectionState.value = "loading";
    loadError.value = "";
    try {
        principalRow.value = await api.getAgentPrincipal(member.memberId);
        sectionState.value = "ready";
    } catch (cause) {
        principalRow.value = null;
        if (isPrincipalNotFound(cause)) {
            sectionState.value = "missing";
            return;
        }
        logger.warn("Failed to load the Agent principal for the member detail", cause);
        loadError.value = t("orgMembers.agentAbilityError");
        sectionState.value = "failed";
    }
}

const principal = computed<AgentPrincipalDetail | null>(() => {
    const row = principalRow.value;
    if (!row || sectionState.value !== "ready") return null;
    return {
        principalId: row.principalId,
        name: row.name,
        origin: row.origin,
        templateName: row.templateName,
        createdAt: row.createdAt,
        disabled: row.disabled,
        defaultModelProvider: row.defaultModelProvider ?? null,
        defaultModelName: row.defaultModelName ?? null,
        allowedModels: row.allowedModels ?? null,
        hooks: row.hooks ?? null,
        contextPolicy: row.contextPolicy ?? null,
        delegationPolicy: row.delegationPolicy ?? null,
        acceptsDelegation: row.acceptsDelegation,
        systemPrompt: row.systemPrompt ?? null,
    };
});

const modelLabel = computed(() => {
    const provider = principal.value?.defaultModelProvider;
    const model = principal.value?.defaultModelName;
    if (!model) return t("orgMembers.agentAbilityModelNone");
    return provider ? `${provider} / ${model}` : model;
});

const skillsPrincipal = computed(() =>
    principal.value ? { id: principal.value.principalId, name: principal.value.name } : null,
);

function onDetailChanged(patch: Partial<AgentPrincipalDetail> & { principalId: string }): void {
    const row = principalRow.value;
    if (!row || row.principalId !== patch.principalId) return;
    principalRow.value = {
        ...row,
        defaultModelProvider:
            patch.defaultModelProvider === undefined
                ? row.defaultModelProvider
                : patch.defaultModelProvider,
        defaultModelName:
            patch.defaultModelName === undefined ? row.defaultModelName : patch.defaultModelName,
        hooks: patch.hooks === undefined ? row.hooks : patch.hooks,
        contextPolicy: patch.contextPolicy === undefined ? row.contextPolicy : patch.contextPolicy,
        delegationPolicy:
            patch.delegationPolicy === undefined ? row.delegationPolicy : patch.delegationPolicy,
        acceptsDelegation:
            patch.acceptsDelegation === undefined ? row.acceptsDelegation : patch.acceptsDelegation,
        disabled: patch.disabled === undefined ? row.disabled : patch.disabled,
    };
}

watch(
    () => [props.member.memberId, props.member.memberKind, props.member.origin] as const,
    () => {
        principalRow.value = null;
        detailOpen.value = false;
        skillsOpen.value = false;
        void loadAgent();
    },
    { immediate: true },
);
</script>

<template>
    <section class="border-t pt-4" data-testid="org-member-detail-instance-agent">
        <h3 class="text-sm font-semibold">{{ t("orgMembers.agentAbilityTitle") }}</h3>
        <p class="mt-1 text-xs text-muted-foreground">
            {{ t("orgMembers.agentAbilityDesc") }}
        </p>

        <p
            v-if="sectionState === 'loading'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-instance-agent-loading"
        >
            {{ t("orgMembers.agentAbilityLoading") }}
        </p>
        <p
            v-else-if="sectionState === 'missing'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-instance-agent-missing"
        >
            {{ t("orgMembers.agentAbilityMissing") }}
        </p>
        <div
            v-else-if="sectionState === 'failed'"
            class="mt-2 space-y-2"
            data-testid="org-member-detail-instance-agent-failed"
        >
            <p class="text-sm text-destructive">{{ loadError }}</p>
            <Button variant="outline" size="sm" @click="loadAgent">
                {{ t("orgMembers.agentAbilityRetry") }}
            </Button>
        </div>

        <template v-if="principal">
            <dl class="mt-3 grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-xs">
                <dt class="text-muted-foreground">{{ t("orgMembers.agentAbilityModelLabel") }}</dt>
                <dd class="min-w-0 truncate" data-testid="org-member-detail-instance-agent-model">
                    {{ modelLabel }}
                </dd>
                <dt class="text-muted-foreground">
                    {{ t("orgMembers.agentAbilityTemplateLabel") }}
                </dt>
                <dd class="min-w-0 truncate">{{ principal.templateName || "—" }}</dd>
                <dt class="text-muted-foreground">
                    {{ t("agentPrincipalDetail.sectionIdentity") }}
                </dt>
                <dd class="min-w-0 truncate" data-testid="org-member-detail-agent-origin">
                    {{
                        principal.origin === "SYSTEM_PRESET"
                            ? t("agentPrincipalDetail.originSystemPreset")
                            : t("agentPrincipalDetail.originUser")
                    }}
                </dd>
            </dl>
            <div class="mt-3 flex flex-wrap items-center gap-2">
                <Button
                    v-if="skillsGateState === 'allowed'"
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="org-member-detail-instance-agent-skills"
                    @click="skillsOpen = true"
                >
                    {{ t("orgMembers.agentAbilitySkills") }}
                </Button>
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="org-member-detail-instance-agent-detail"
                    @click="detailOpen = true"
                >
                    {{ t("orgMembers.agentAbilityDetail") }}
                </Button>
            </div>
            <p
                v-if="skillsGateState === 'loading'"
                class="mt-2 text-xs text-muted-foreground"
                data-testid="org-member-detail-agent-skills-gate"
                data-gate-state="loading"
            >
                {{ t("orgMembers.agentWriteGateLoading") }}
            </p>
            <p
                v-else-if="skillsGateState === 'error'"
                class="mt-2 text-xs text-muted-foreground"
                data-testid="org-member-detail-agent-skills-gate"
                data-gate-state="error"
            >
                {{ t("orgMembers.agentSkillsGateError") }}
                <Button
                    variant="link"
                    size="sm"
                    class="h-auto p-0 text-xs"
                    @click="void retrySkillsGate()"
                >
                    {{ t("orgMembers.agentWriteGateRetry") }}
                </Button>
            </p>
            <p
                v-else-if="skillsGateState === 'denied'"
                class="mt-2 text-xs text-muted-foreground"
                data-testid="org-member-detail-agent-skills-gate"
                data-gate-state="denied"
            >
                {{ t("orgMembers.agentSkillsForbidden") }}
            </p>
        </template>
    </section>

    <InstanceAgentSkillsDialog
        v-if="skillsOpen && skillsPrincipal"
        :open="true"
        :principal="skillsPrincipal"
        @update:open="skillsOpen = $event"
    />
    <AgentPrincipalDetailDrawer
        v-if="detailOpen && principal"
        :open="true"
        :principal="principal"
        :workspace-id="null"
        :show-danger="principal?.origin === 'USER'"
        @update:open="detailOpen = $event"
        @changed="onDetailChanged"
    />
</template>
