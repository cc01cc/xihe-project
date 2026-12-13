<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useT } from "@/i18n/useT";
import { toast } from "vue-sonner";
import {
    api,
    ApiError,
    type AgentPrincipalSummary,
    type ApiOrgUnitMember,
} from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { validateField } from "../../../lib/formValidation";
import { withErrorCode } from "../../../lib/errorMessages";
import { useInstanceWriteGate } from "../../../composables/useInstanceWriteGate";
import AgentPrincipalDetailDrawer, {
    type AgentPrincipalDetail,
} from "../../../components/settings/AgentPrincipalDetailDrawer.vue";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from "../../../components/ui/dialog";
import { Label } from "../../../components/ui/label";

/**
 * One Agent principal inside the organization-member detail.
 *
 * <p>All Agent principals are organization members. Their provenance is `origin` (`USER` or
 * `SYSTEM_PRESET`); there is no second list or instance-only write prefix. Details and document
 * writes always use the same subject route, while skill binding keeps its existing subject-level
 * endpoint.</p>
 */
const props = defineProps<{ member: ApiOrgUnitMember }>();
const emit = defineEmits<{ changed: [] }>();

const t = useT();
const { state: skillsGateState, retry: retrySkillsGate } =
    useInstanceWriteGate("MANAGE_AGENT_PRINCIPALS");

type SectionState = "loading" | "ready" | "missing" | "failed" | "gate-denied" | "gate-error";

const principalRow = ref<AgentPrincipalSummary | null>(null);
const sectionState = ref<SectionState>("loading");
const loadError = ref("");
const detailOpen = ref(false);
const actionOpen = ref<"clone" | "save-as-template" | null>(null);
const actionName = ref("");
const actionDescription = ref("");
const actionBusy = ref(false);
const actionError = ref("");
/**
 * 两个字段共用一次提交尝试标记：模板名 / 描述都只在点提交后才显示红字。
 * 名称只判「必填 + 长度 + 控制字符」：CP 的模板表名称只要求非空（TEXT 列），
 * clone 分支另走 NameFormat，同一格同时喂两条契约 ⇒ 取两者都能满足的通用档。
 */
const tried = ref(false);
const actionNameValidation = computed(() =>
    validateField("text.required.medium", actionName.value, { touched: tried.value }),
);
const actionDescriptionValidation = computed(() =>
    validateField("text.optional.medium", actionDescription.value, { touched: tried.value }),
);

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

function applyGateState(): void {
    if (principalRow.value) return;
    if (skillsGateState.value === "denied") {
        sectionState.value = "gate-denied";
    } else if (skillsGateState.value === "error") {
        sectionState.value = "gate-error";
    } else if (sectionState.value === "gate-denied" || sectionState.value === "gate-error") {
        sectionState.value = "loading";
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
        void loadAgent();
    },
    { immediate: true },
);
watch(skillsGateState, () => applyGateState(), { immediate: true });

function openAction(kind: "clone" | "save-as-template"): void {
    const row = principalRow.value;
    if (!row || skillsGateState.value !== "allowed") return;
    actionOpen.value = kind;
    actionError.value = "";
    tried.value = false;
    actionName.value =
        kind === "clone" ? t("agentTemplates.cloneTitle") : t("agentTemplates.saveAsTitle");
    actionDescription.value = "";
}

onMounted(() => {
    // The instance detail section may mount before the projection; the three-state gate owns retry.
    void retrySkillsGate();
});

async function confirmAction(): Promise<void> {
    const row = principalRow.value;
    const kind = actionOpen.value;
    if (!row || !kind || actionBusy.value) return;
    if (skillsGateState.value !== "allowed") {
        actionError.value = t("agentTemplates.actionForbidden");
        return;
    }
    tried.value = true;
    // 名称与描述都只在点提交后才显示红字；非法值时保留窗口，不发必然 400 的请求。
    if (
        actionNameValidation.value.submitDisabled ||
        actionDescriptionValidation.value.submitDisabled
    ) {
        return;
    }
    actionBusy.value = true;
    actionError.value = "";
    try {
        if (kind === "clone") {
            await api.cloneAgentPrincipal(row.principalId, {
                mode: "runtime",
                name: actionName.value.trim(),
            });
            toast.success(t("agentTemplates.cloneDone", { name: actionName.value }));
            emit("changed");
        } else {
            const saved = await api.saveAgentPrincipalAsTemplate(row.principalId, {
                name: actionName.value.trim(),
                description: actionDescription.value.trim() || undefined,
                scope: "user",
            });
            toast.success(t("agentTemplates.saveAsDone", { name: saved.name ?? actionName.value }));
            // 保存模板同样改写了实例内的模板清单；两分支统一走同一写后失效链路，
            // 否则 clone 会刷新、save-as-template 不会，读面停在旧值。
            emit("changed");
        }
        actionOpen.value = null;
    } catch (cause) {
        logger.warn("Agent template action failed", cause);
        const code = cause instanceof ApiError ? cause.problem.code : "";
        actionError.value = withErrorCode(t("agentTemplates.actionFailed"), code);
    } finally {
        actionBusy.value = false;
    }
}
</script>

<template>
    <section
        v-if="skillsGateState !== 'denied'"
        class="border-t pt-4"
        data-testid="org-member-detail-instance-agent"
    >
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
        <p
            v-else-if="sectionState === 'gate-denied'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-instance-agent-gate-denied"
        >
            {{ t("agentTemplates.actionForbidden") }}
        </p>
        <div
            v-else-if="sectionState === 'gate-error'"
            class="mt-2 space-y-2"
            data-testid="org-member-detail-instance-agent-gate-error"
        >
            <p class="text-sm text-muted-foreground">
                {{ t("orgMembers.agentSkillsGateError") }}
            </p>
            <Button
                variant="link"
                size="sm"
                class="h-auto p-0 text-xs"
                @click="void retrySkillsGate()"
            >
                {{ t("orgMembers.agentWriteGateRetry") }}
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
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="org-member-detail-instance-agent-detail"
                    @click="detailOpen = true"
                >
                    {{ t("orgMembers.agentAbilityDetail") }}
                </Button>
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="org-member-detail-agent-clone"
                    :disabled="skillsGateState !== 'allowed'"
                    @click="openAction('clone')"
                >
                    {{ t("agentTemplates.actionClone") }}
                </Button>
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="org-member-detail-agent-save-as-template"
                    :disabled="skillsGateState !== 'allowed'"
                    @click="openAction('save-as-template')"
                >
                    {{ t("agentTemplates.actionSaveAsTemplate") }}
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
        </template>
    </section>

    <AgentPrincipalDetailDrawer
        v-if="detailOpen && principal"
        :open="true"
        :principal="principal"
        :workspace-id="null"
        :exec-toggle="true"
        :exec-toggle-editable="skillsGateState === 'allowed'"
        :show-danger="principal?.origin === 'USER'"
        @update:open="detailOpen = $event"
        @changed="onDetailChanged"
    />
    <Dialog
        :open="actionOpen !== null"
        @update:open="(open: boolean) => !open && (actionOpen = null)"
    >
        <DialogContent width="form" data-testid="agent-template-action-dialog">
            <DialogHeader>
                <DialogTitle>
                    {{
                        actionOpen === "clone"
                            ? t("agentTemplates.cloneTitle")
                            : t("agentTemplates.saveAsTitle")
                    }}
                </DialogTitle>
                <DialogDescription>
                    {{
                        actionOpen === "clone"
                            ? t("agentTemplates.cloneDesc")
                            : t("agentTemplates.saveAsDesc")
                    }}
                </DialogDescription>
            </DialogHeader>
            <div class="space-y-3">
                <div class="space-y-1">
                    <Label for="agent-template-action-name">
                        {{
                            actionOpen === "clone"
                                ? t("agentTemplates.cloneName")
                                : t("agentTemplates.saveAsName")
                        }}
                    </Label>
                    <Input
                        id="agent-template-action-name"
                        v-model="actionName"
                        data-form-field="text.required.medium"
                        data-testid="agent-template-action-name"
                        :disabled="actionBusy"
                    />
                    <p
                        v-if="actionNameValidation.showError"
                        class="text-xs text-destructive"
                        data-testid="agent-template-action-name-error"
                    >
                        {{ t(actionNameValidation.primaryIssue!.messageKey) }}
                    </p>
                </div>
                <div v-if="actionOpen === 'save-as-template'" class="space-y-3">
                    <div class="space-y-1">
                        <Label for="agent-template-action-description">
                            {{ t("agentTemplates.saveAsDescription") }}
                        </Label>
                        <Input
                            id="agent-template-action-description"
                            v-model="actionDescription"
                            data-form-field="text.optional.medium"
                            data-testid="agent-template-action-description"
                            :disabled="actionBusy"
                        />
                        <p
                            v-if="actionDescriptionValidation.showError"
                            class="text-xs text-destructive"
                            data-testid="agent-template-action-description-error"
                        >
                            {{ t(actionDescriptionValidation.primaryIssue!.messageKey) }}
                        </p>
                    </div>
                    <p class="text-xs text-muted-foreground">
                        {{ t("agentTemplates.saveAsScopeHint") }}
                    </p>
                </div>
                <p
                    class="rounded-md border border-amber-500/40 px-2 py-1 text-xs text-amber-700"
                    data-testid="agent-template-action-no-copy"
                >
                    {{ t("agentTemplates.noCopyNotice") }}
                </p>
                <p
                    v-if="actionError"
                    class="font-mono text-xs break-words text-destructive"
                    data-testid="agent-template-action-error"
                >
                    {{ actionError }}
                </p>
            </div>
            <DialogFooter>
                <Button
                    type="button"
                    variant="outline"
                    :disabled="actionBusy"
                    data-testid="agent-template-action-cancel"
                    @click="actionOpen = null"
                >
                    {{ t("agentTemplates.confirmCancel") }}
                </Button>
                <Button
                    type="button"
                    :disabled="
                        actionBusy ||
                        actionNameValidation.submitDisabled ||
                        actionDescriptionValidation.submitDisabled
                    "
                    data-testid="agent-template-action-confirm"
                    @click="void confirmAction()"
                >
                    {{
                        actionOpen === "clone"
                            ? t("agentTemplates.cloneConfirm")
                            : t("agentTemplates.saveAsConfirm")
                    }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
