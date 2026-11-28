<script setup lang="ts">
import { computed, ref } from "vue";
import { useI18n } from "vue-i18n";
import { Check, Copy, LoaderCircle } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";
import { api, ApiError, type ApiOrgUnitNode } from "../../../composables/api";
import { validateField } from "../../../lib/formValidation";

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

type MemberKind = "human" | "agent_principal";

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
    return agentName.value.trim().length === 0 || (nameCheck.value?.submitDisabled ?? true);
});

const fieldsDisabled = computed(() => busy.value || pendingSubject.value !== null);

function problemText(cause: unknown): string {
    if (cause instanceof ApiError) {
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
        <td colspan="5" class="bg-muted/30 px-4 py-3">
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
                        />
                        <p class="text-xs text-muted-foreground">
                            {{ t("orgMembers.createAgentNameHint") }}
                        </p>
                    </div>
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
                        <LoaderCircle v-if="busy" class="mr-1 size-3 animate-spin" />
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
