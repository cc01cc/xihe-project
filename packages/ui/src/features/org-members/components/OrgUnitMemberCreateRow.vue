<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { Check, Copy } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";
import { api, ApiError, type ApiOrgUnitNode } from "../../../composables/api";
import { validateField } from "../../../lib/formValidation";
import { useConfigStore } from "../../../stores/config";
import { chatModelNamesOf } from "../../../services/providerConnectionService";
import AgentModelBindingFields, {
    type AgentModelBindingDraft,
} from "../../../components/settings/AgentModelBindingFields.vue";
import {
    bindingComplete,
    emptyBinding,
    modelIntentOf,
} from "../../../components/settings/instance-agents/binding";

/**
 * task-1449：成员表里的「新建成员」内联行。
 *
 * <p>取代 `OrgUnitMemberCreateDialog` 的弹窗形态：点「＋ 新建成员」就在表里长出一行，
 * 类型是同一行的字段，保存即创建并放进当前单元。人类 `POST /users` 的一次性密码
 * 仍在行内展示一次；创建成功但加入单元失败时保留主体 id，重试只重发加入，不重复建号。</p>
 */
const props = defineProps<{ unit: ApiOrgUnitNode; refresh?: () => unknown }>();
const emit = defineEmits<{ created: []; close: []; cancel: [] }>();
const { t } = useI18n();
const configStore = useConfigStore();

type MemberKind = "human" | "agent_principal";
type TemplateSummary = Awaited<ReturnType<typeof api.getAgentTemplates>>["templates"][number];

const kind = ref<MemberKind>("human");
const email = ref("");
const username = ref("");
const displayName = ref("");
const agentName = ref("");
const busy = ref(false);
const problem = ref("");
const temporary = ref<{ account: string; password: string } | null>(null);
const copied = ref(false);
const pendingSubject = ref<{ id: string; kind: MemberKind } | null>(null);
const modelBinding = ref<AgentModelBindingDraft>(emptyBinding());
const templateChoice = ref("__default__");
const templates = ref<TemplateSummary[]>([]);
const templatesLoading = ref(false);
const templatesError = ref("");

const emailCheck = computed(() => validateField("orgMember.email", email.value));
const usernameCheck = computed(() =>
    username.value.trim() ? validateField("username", username.value) : null,
);
const nameCheck = computed(() =>
    kind.value === "human"
        ? displayName.value.trim()
            ? validateField("principal.name", displayName.value)
            : null
        : validateField("principal.name", agentName.value),
);
const agentNameInvalid = computed(
    () =>
        kind.value === "agent_principal" &&
        agentName.value.trim().length > 0 &&
        (nameCheck.value?.submitDisabled ?? false),
);

const submitDisabled = computed(() => {
    if (busy.value) return true;
    if (pendingSubject.value) return false;
    if (kind.value === "human") {
        return (
            emailCheck.value.submitDisabled ||
            (usernameCheck.value?.submitDisabled ?? false) ||
            (nameCheck.value?.submitDisabled ?? false)
        );
    }
    return (
        agentName.value.trim().length === 0 ||
        (nameCheck.value?.submitDisabled ?? true) ||
        !bindingComplete(modelBinding.value)
    );
});

const fieldsDisabled = computed(() => busy.value || pendingSubject.value !== null);

const modelUnavailable = computed(() => {
    if (!configStore.providerConnectionsLoaded) return false;
    if (configStore.providerConnectionsError || configStore.modelError) return true;
    return !configStore.providerConnections.some(
        (connection) =>
            connection.operation === "chat" &&
            connection.enabled &&
            chatModelNamesOf(connection, configStore.modelCache.providers).length > 0,
    );
});

async function loadTemplateOptions(): Promise<void> {
    templatesLoading.value = true;
    templatesError.value = "";
    try {
        const [user, instance] = await Promise.allSettled([
            api.getAgentTemplates("user"),
            api.getAgentTemplates("instance"),
        ]);
        const merged = new Map<string, TemplateSummary>();
        for (const result of [user, instance]) {
            if (result.status !== "fulfilled") continue;
            for (const template of result.value.templates) merged.set(template.id, template);
        }
        templates.value = [...merged.values()];
        if (user.status === "rejected" && instance.status === "rejected") {
            templatesError.value = problemText(user.reason);
        }
    } finally {
        templatesLoading.value = false;
    }
}

onMounted(() => {
    void loadTemplateOptions();
});

function problemText(cause: unknown): string {
    if (cause instanceof ApiError) {
        if (cause.problem.code === "INVALID_NAME_FORMAT") {
            return t("settings.instanceResources.agents.nameInvalid");
        }
        const detail = cause.problem.detail ?? cause.message;
        return `${cause.problem.code ? cause.problem.code + " · " : ""}${detail}`;
    }
    return String(cause);
}

function reset(): void {
    kind.value = "human";
    email.value = "";
    username.value = "";
    displayName.value = "";
    agentName.value = "";
    busy.value = false;
    problem.value = "";
    temporary.value = null;
    copied.value = false;
    pendingSubject.value = null;
    modelBinding.value = emptyBinding();
    templateChoice.value = "__default__";
}

function finish(): void {
    reset();
    emit("close");
}

function cancel(): void {
    reset();
    emit("cancel");
}

async function copyPassword(): Promise<void> {
    if (!temporary.value) return;
    try {
        await navigator.clipboard.writeText(temporary.value.password);
        copied.value = true;
    } catch {
        copied.value = false;
    }
}

async function placePending(): Promise<void> {
    const pending = pendingSubject.value;
    if (!pending) return;
    await api.placeOrgUnitMember(props.unit.id, pending.id, { memberKind: pending.kind });
    pendingSubject.value = null;
    emit("created");
    if (!temporary.value) finish();
}

async function submit(): Promise<void> {
    if (submitDisabled.value) return;
    busy.value = true;
    problem.value = "";
    try {
        if (!pendingSubject.value) {
            if (kind.value === "human") {
                const created = await api.createUser({
                    email: emailCheck.value.normalizedValue,
                    username: username.value.trim() || undefined,
                    name: displayName.value.trim() || undefined,
                });
                pendingSubject.value = { id: created.user.id, kind: "human" };
                if (created.temporaryPassword) {
                    temporary.value = {
                        account: created.user.email,
                        password: created.temporaryPassword,
                    };
                }
            } else {
                const created = await api.createAgentPrincipal({
                    name: agentName.value.trim(),
                    ...(templateChoice.value !== "__default__"
                        ? { templateId: templateChoice.value }
                        : {}),
                    ...(modelBinding.value.model ? modelIntentOf(modelBinding.value) : {}),
                });
                pendingSubject.value = { id: created.principalId, kind: "agent_principal" };
            }
        }
        await placePending();
        await props.refresh?.();
    } catch (cause) {
        problem.value = problemText(cause);
    } finally {
        busy.value = false;
    }
}
</script>

<template>
    <tr data-testid="org-member-create-row">
        <td colspan="6" class="bg-muted/30 px-4 py-3">
            <div v-if="temporary" class="space-y-2" data-testid="org-member-create-password">
                <p class="text-sm">
                    {{ t("orgMembers.createPasswordDesc", { account: temporary.account }) }}
                </p>
                <div class="flex items-center gap-2">
                    <code
                        class="min-w-0 flex-1 truncate rounded-md border bg-background px-2 py-1 font-mono text-sm"
                        data-testid="org-member-create-password-value"
                        >{{ temporary.password }}</code
                    >
                    <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        data-testid="org-member-create-copy"
                        @click="void copyPassword()"
                    >
                        <Check v-if="copied" class="mr-1 size-3" />
                        <Copy v-else class="mr-1 size-3" />
                        {{ copied ? t("orgMembers.createCopied") : t("orgMembers.createCopy") }}
                    </Button>
                </div>
                <p class="text-xs text-destructive">{{ t("orgMembers.createPasswordOnce") }}</p>
                <div class="flex justify-end">
                    <Button
                        type="button"
                        size="sm"
                        data-testid="org-member-create-done"
                        @click="finish"
                    >
                        {{ t("orgMembers.createDone") }}
                    </Button>
                </div>
            </div>

            <div v-else class="space-y-2">
                <div class="flex flex-wrap items-center gap-2">
                    <span class="text-sm font-medium">{{ t("orgMembers.createKindLabel") }}</span>
                    <div
                        class="flex gap-1"
                        role="radiogroup"
                        :aria-label="t('orgMembers.createKindLabel')"
                    >
                        <Button
                            type="button"
                            role="radio"
                            :aria-checked="kind === 'human'"
                            :variant="kind === 'human' ? 'default' : 'outline'"
                            size="sm"
                            :disabled="fieldsDisabled"
                            data-testid="org-member-create-kind-human"
                            @click="kind = 'human'"
                        >
                            {{ t("orgMembers.kindHuman") }}
                        </Button>
                        <Button
                            type="button"
                            role="radio"
                            :aria-checked="kind === 'agent_principal'"
                            :variant="kind === 'agent_principal' ? 'default' : 'outline'"
                            size="sm"
                            :disabled="fieldsDisabled"
                            data-testid="org-member-create-kind-agent"
                            @click="kind = 'agent_principal'"
                        >
                            {{ t("orgMembers.kindAgent") }}
                        </Button>
                    </div>
                    <p class="text-xs text-muted-foreground">
                        {{ t("orgMembers.createIntoUnit", { name: unit.name }) }}
                    </p>
                </div>

                <div v-if="kind === 'human'" class="grid gap-2 md:grid-cols-3">
                    <div class="space-y-1">
                        <label class="text-xs font-medium" for="org-member-create-email">{{
                            t("orgMembers.createEmailLabel")
                        }}</label>
                        <Input
                            id="org-member-create-email"
                            v-model="email"
                            type="email"
                            data-form-field="orgMember.email"
                            data-testid="org-member-create-email"
                            :disabled="fieldsDisabled"
                            :aria-invalid="emailCheck.submitDisabled && email.length > 0"
                        />
                        <p
                            v-if="emailCheck.submitDisabled && email.length > 0"
                            class="text-xs text-destructive"
                            data-testid="org-member-create-email-error"
                        >
                            {{
                                t(
                                    emailCheck.primaryIssue?.messageKey ??
                                        "orgMembers.createEmailInvalid",
                                )
                            }}
                        </p>
                    </div>
                    <div class="space-y-1">
                        <label class="text-xs font-medium" for="org-member-create-username">{{
                            t("orgMembers.createUsernameLabel")
                        }}</label>
                        <Input
                            id="org-member-create-username"
                            v-model="username"
                            data-form-field="username"
                            data-testid="org-member-create-username"
                            :disabled="fieldsDisabled"
                        />
                    </div>
                    <div class="space-y-1">
                        <label class="text-xs font-medium" for="org-member-create-name">{{
                            t("orgMembers.createNameLabel")
                        }}</label>
                        <Input
                            id="org-member-create-name"
                            v-model="displayName"
                            data-form-field="principal.name"
                            data-testid="org-member-create-name"
                            :disabled="fieldsDisabled"
                        />
                    </div>
                </div>

                <div v-else class="grid gap-2 md:grid-cols-2">
                    <div class="space-y-1">
                        <label class="text-xs font-medium" for="org-member-create-agent-name">{{
                            t("orgMembers.createAgentNameLabel")
                        }}</label>
                        <Input
                            id="org-member-create-agent-name"
                            v-model="agentName"
                            data-form-field="principal.name"
                            data-testid="org-member-create-agent-name"
                            :disabled="fieldsDisabled"
                            :aria-invalid="agentNameInvalid"
                        />
                        <p
                            class="text-xs"
                            :class="agentNameInvalid ? 'text-destructive' : 'text-muted-foreground'"
                            data-testid="org-member-create-agent-name-hint"
                        >
                            {{
                                agentNameInvalid
                                    ? t("settings.instanceResources.agents.nameInvalid")
                                    : t("orgMembers.createAgentNameHint")
                            }}
                        </p>
                    </div>
                </div>

                <div v-if="kind === 'agent_principal'" class="space-y-2">
                    <div class="space-y-1">
                        <label class="text-xs font-medium" for="org-member-create-template">{{
                            t("orgMembers.createTemplateLabel")
                        }}</label>
                        <Select
                            v-model="templateChoice"
                            :disabled="fieldsDisabled || templatesLoading || templates.length === 0"
                        >
                            <SelectTrigger
                                id="org-member-create-template"
                                class="w-full"
                                data-testid="org-member-create-template"
                            >
                                <SelectValue :placeholder="t('orgMembers.createTemplateDefault')" />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem value="__default__">
                                    {{ t("orgMembers.createTemplateDefault") }}
                                </SelectItem>
                                <SelectItem
                                    v-for="template in templates"
                                    :key="template.id"
                                    :value="template.id"
                                >
                                    {{ template.name }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                        <p class="text-xs text-muted-foreground">
                            {{ t("orgMembers.createTemplateHint") }}
                        </p>
                        <p
                            v-if="templatesLoading"
                            class="text-xs text-muted-foreground"
                            data-testid="org-member-create-template-loading"
                        >
                            {{ t("orgMembers.createTemplateLoading") }}
                        </p>
                        <p
                            v-else-if="templatesError"
                            class="text-xs text-destructive"
                            data-testid="org-member-create-template-error"
                        >
                            {{ t("orgMembers.createTemplateUnavailable") }}
                        </p>
                        <p
                            v-else-if="templates.length === 0"
                            class="text-xs text-muted-foreground"
                            data-testid="org-member-create-template-empty"
                        >
                            {{ t("orgMembers.createTemplateEmpty") }}
                        </p>
                    </div>
                    <AgentModelBindingFields
                        v-model="modelBinding"
                        field-prefix="org-member-create-model"
                        hint-prefix="org-member-create-model-hint"
                        hide-restrict
                        :disabled="fieldsDisabled"
                    />
                    <p
                        v-if="modelUnavailable"
                        class="text-xs text-muted-foreground"
                        data-testid="org-member-create-model-unavailable"
                    >
                        {{ t("orgMembers.createModelUnavailable") }}
                    </p>
                </div>

                <p
                    v-if="pendingSubject"
                    class="text-xs text-amber-600"
                    data-testid="org-member-create-pending"
                >
                    {{ t("orgMembers.createPendingPlace") }}
                </p>
                <p
                    v-if="problem"
                    class="font-mono text-xs break-words text-destructive"
                    data-testid="org-member-create-problem"
                >
                    {{ problem }}
                </p>
                <div class="flex justify-end gap-2">
                    <Button
                        type="button"
                        variant="ghost"
                        size="sm"
                        :disabled="busy"
                        @click="cancel"
                    >
                        {{ t("orgMembers.writeCancel") }}
                    </Button>
                    <Button
                        type="button"
                        size="sm"
                        data-testid="org-member-create-submit"
                        :disabled="submitDisabled"
                        @click="void submit()"
                    >
                        <LoaderCircle v-if="busy" class="mr-1 size-3" />
                        {{
                            busy
                                ? t("orgMembers.writeBusy")
                                : pendingSubject
                                  ? t("orgMembers.createRetryPlace")
                                  : t("orgMembers.createSubmit")
                        }}
                    </Button>
                </div>
            </div>
        </td>
    </tr>
</template>
