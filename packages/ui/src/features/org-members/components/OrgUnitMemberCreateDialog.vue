<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Check, Copy } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { Button } from "../../../components/ui/button";
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from "../../../components/ui/dialog";
import { Input } from "../../../components/ui/input";
import { Label } from "../../../components/ui/label";
import { api, ApiError, type ApiOrgUnitNode } from "../../../composables/api";
import { validateField } from "../../../lib/formValidation";

/**
 * task-1400 M5（用户 2026-11-28 裁定）：**创建成员就发生在当前选中单元的成员表里**。
 *
 * <p>「表内/表底 ＋」→ 一个对话框、**同一个表单**：顶部选「类型 = 人类 / 智能体」，
 * 选中哪个类型就展开该类型的字段，**一个提交按钮**。不做下一步向导、不开第二个窗口。</p>
 *
 * <p>两条创建链路的差别只在「先建主体、再放进单元」的前半步：
 * 人类 `POST /users`（不给密码 ⇒ 服务端生成一次性 `temporaryPassword`，页内展示 + 一键复制，
 * 不发邮件）；智能体 `POST /agent-principals`。后半步都走 `PUT .../members/{id}`，
 * 成功后只回调父级重取读面（J5：不在这里改本地副本）。</p>
 */
const props = defineProps<{
    unit: ApiOrgUnitNode | null;
    open: boolean;
    /** 写成功后父级重取成员表（同文件出现的刷新调用，非跨函数记账）。 */
    refresh?: () => unknown;
}>();
const emit = defineEmits<{ "update:open": [value: boolean]; created: [] }>();
const { t } = useI18n();

type MemberKind = "human" | "agent_principal";

const kind = ref<MemberKind>("human");
const email = ref("");
const username = ref("");
const displayName = ref("");
const agentName = ref("");
const busy = ref(false);
const problem = ref("");
/** 一次性临时密码：只在本次创建成功后展示，关闭即丢弃（不落 store、不写 localStorage）。 */
const temporary = ref<{ account: string; password: string } | null>(null);
const copied = ref(false);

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
    if (busy.value || !props.unit) return true;
    if (kind.value === "human") {
        return (
            emailCheck.value.submitDisabled ||
            (usernameCheck.value?.submitDisabled ?? false) ||
            (nameCheck.value?.submitDisabled ?? false)
        );
    }
    return agentName.value.trim().length === 0 || (nameCheck.value?.submitDisabled ?? true);
});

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
}

function onOpenChange(value: boolean): void {
    if (!value) reset();
    emit("update:open", value);
}

/** 关掉一次性密码页 = 用户已抄走；这里不提供第二次展示。 */
function finish(): void {
    reset();
    emit("update:open", false);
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

function problemText(cause: unknown): string {
    if (cause instanceof ApiError) {
        const detail = cause.problem.detail ?? cause.message;
        return `${cause.problem.code ? cause.problem.code + " · " : ""}${detail}`;
    }
    return String(cause);
}

async function submit(): Promise<void> {
    if (!props.unit || submitDisabled.value) return;
    busy.value = true;
    problem.value = "";
    try {
        let memberId: string;
        if (kind.value === "human") {
            const created = await api.createUser({
                email: emailCheck.value.normalizedValue,
                username: username.value.trim() || undefined,
                name: displayName.value.trim() || undefined,
            });
            memberId = created.user.id;
            if (created.temporaryPassword) {
                temporary.value = {
                    account: created.user.email,
                    password: created.temporaryPassword,
                };
            }
        } else {
            const created = await api.createAgentPrincipal({ name: agentName.value.trim() });
            memberId = created.principalId;
        }
        // 新建的主体必然还没有工作区归属 ⇒ 不需要 409 搬移确认；真出现时按服务端原文展示。
        await api.placeOrgUnitMember(props.unit.id, memberId, { memberKind: kind.value });
        await props.refresh?.();
        emit("created");
        if (!temporary.value) finish();
    } catch (cause) {
        problem.value = problemText(cause);
    } finally {
        busy.value = false;
    }
}

watch(
    () => props.open,
    (open) => {
        if (open) {
            problem.value = "";
        }
    },
);
</script>

<template>
    <Dialog :open="open" @update:open="onOpenChange">
        <DialogContent width="form" data-testid="org-member-create-dialog">
            <DialogHeader>
                <DialogTitle>{{ t("orgMembers.createTitle") }}</DialogTitle>
                <DialogDescription>{{ t("orgMembers.createDesc") }}</DialogDescription>
            </DialogHeader>

            <!-- 一次性密码：创建成功后就地替换表单内容，主操作只剩「我已保存」。 -->
            <div v-if="temporary" class="space-y-3" data-testid="org-member-create-password">
                <p class="text-sm">
                    {{ t("orgMembers.createPasswordDesc", { account: temporary.account }) }}
                </p>
                <div class="flex items-center gap-2">
                    <code
                        class="min-w-0 flex-1 truncate rounded-md border bg-muted px-2 py-1 font-mono text-sm"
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
            </div>

            <div v-else class="space-y-3">
                <!-- 类型是**同一个表单里的字段**：切它只换下面展开的字段，不跳步骤、不开新窗口。 -->
                <div class="space-y-2">
                    <span class="text-sm font-medium">{{ t("orgMembers.createKindLabel") }}</span>
                    <div
                        class="flex gap-2"
                        role="radiogroup"
                        :aria-label="t('orgMembers.createKindLabel')"
                    >
                        <Button
                            type="button"
                            role="radio"
                            :aria-checked="kind === 'human'"
                            :variant="kind === 'human' ? 'default' : 'outline'"
                            size="sm"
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
                            data-testid="org-member-create-kind-agent"
                            @click="kind = 'agent_principal'"
                        >
                            {{ t("orgMembers.kindAgent") }}
                        </Button>
                    </div>
                </div>

                <template v-if="kind === 'human'">
                    <div class="space-y-2">
                        <Label for="org-member-create-email">{{
                            t("orgMembers.createEmailLabel")
                        }}</Label>
                        <Input
                            id="org-member-create-email"
                            v-model="email"
                            type="email"
                            data-form-field="orgMember.email"
                            data-testid="org-member-create-email"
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
                    <div class="space-y-2">
                        <Label for="org-member-create-username">{{
                            t("orgMembers.createUsernameLabel")
                        }}</Label>
                        <Input
                            id="org-member-create-username"
                            v-model="username"
                            data-form-field="username"
                            data-testid="org-member-create-username"
                        />
                        <p class="text-xs text-muted-foreground">
                            {{ t("orgMembers.createUsernameHint") }}
                        </p>
                    </div>
                    <div class="space-y-2">
                        <Label for="org-member-create-name">{{
                            t("orgMembers.createNameLabel")
                        }}</Label>
                        <Input
                            id="org-member-create-name"
                            v-model="displayName"
                            data-form-field="principal.name"
                            data-testid="org-member-create-name"
                        />
                    </div>
                </template>

                <template v-else>
                    <div class="space-y-2">
                        <Label for="org-member-create-agent-name">{{
                            t("orgMembers.createAgentNameLabel")
                        }}</Label>
                        <Input
                            id="org-member-create-agent-name"
                            v-model="agentName"
                            data-form-field="principal.name"
                            data-testid="org-member-create-agent-name"
                        />
                        <p class="text-xs text-muted-foreground">
                            {{ t("orgMembers.createAgentNameHint") }}
                        </p>
                    </div>
                </template>

                <p
                    v-if="!unit"
                    class="text-xs text-amber-600"
                    data-testid="org-member-create-needs-unit"
                >
                    {{ t("orgMembers.createNeedsUnit") }}
                </p>
                <p
                    v-if="problem"
                    class="font-mono text-xs break-words text-destructive"
                    data-testid="org-member-create-problem"
                >
                    {{ problem }}
                </p>
            </div>

            <DialogFooter>
                <Button
                    v-if="temporary"
                    type="button"
                    data-testid="org-member-create-done"
                    @click="finish"
                >
                    {{ t("orgMembers.createDone") }}
                </Button>
                <template v-else>
                    <Button
                        type="button"
                        variant="ghost"
                        :disabled="busy"
                        @click="onOpenChange(false)"
                    >
                        {{ t("orgMembers.writeCancel") }}
                    </Button>
                    <Button
                        type="button"
                        data-testid="org-member-create-submit"
                        :disabled="submitDisabled"
                        @click="void submit()"
                    >
                        <LoaderCircle v-if="busy" class="mr-1 size-3" />
                        {{ busy ? t("orgMembers.writeBusy") : t("orgMembers.createSubmit") }}
                    </Button>
                </template>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
