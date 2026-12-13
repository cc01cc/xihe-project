<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import { toast } from "vue-sonner";
import { Eye, EyeOff } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import Dialog from "../../ui/dialog/Dialog.vue";
import DialogContent from "../../ui/dialog/DialogContent.vue";
import DialogHeader from "../../ui/dialog/DialogHeader.vue";
import DialogTitle from "../../ui/dialog/DialogTitle.vue";
import DialogDescription from "../../ui/dialog/DialogDescription.vue";
import DialogFooter from "../../ui/dialog/DialogFooter.vue";
import { Button } from "../../ui/button";
import { Input } from "../../ui/input";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../../ui/select";
import { FieldControl, FieldError, FieldLabel, FieldRoot, FormRoot } from "reka-ui";
import { api, ApiError, type ApiWorkspace } from "../../../composables/api";
import { validateField } from "../../../lib/formValidation";
import { logger } from "../../../lib/logger";
import { workspaceDisplayName } from "../../../lib/workspaceName";
import { useCredentialsStore } from "../../../stores/credentials";
import { credentialErrorText } from "./errorText";
import type {
    CredentialDeliveryTier,
    CredentialKind,
    CredentialOwnerType,
    CredentialSummary,
} from "../../../types";

const props = withDefaults(
    defineProps<{
        open: boolean;
        /**
         * 从 ProviderHub 打开时由调用方定作用域（USER / WORKSPACE / INSTANCE），
         * 并锁住归属选择 —— 用户是在「给这条连接建凭据」，不是在管理页里自由选层。
         */
        defaultOwnerType?: CredentialOwnerType;
        defaultWorkspaceId?: string;
    }>(),
    { open: false, defaultOwnerType: undefined, defaultWorkspaceId: "" },
);

const emit = defineEmits<{
    close: [];
    /** 带上新建出来的行，调用方要拿 id 直接回填绑定。 */
    created: [credential: CredentialSummary];
}>();

const t = useT(),
    store = useCredentialsStore();

const label = ref(""),
    kind = ref<CredentialKind>("token"),
    deliveryTier = ref<CredentialDeliveryTier>("lease"),
    ownerType = ref<CredentialOwnerType>("USER"),
    workspaceId = ref(""),
    token = ref(""),
    accessKey = ref(""),
    secretKey = ref(""),
    tokenVisible = ref(false),
    accessKeyVisible = ref(false),
    secretKeyVisible = ref(false),
    submitting = ref(false),
    /** server-side errors keyed by field name, cleared by reka on edit. */
    serverErrors = ref<Record<string, string | string[]>>({});

const workspaces = ref<ApiWorkspace[]>([]),
    workspacesLoading = ref(false);

/**
 * 提交门控：与既有 reka `FieldRoot.validate` 并存 —— reka 管「空值提示」，共享校验器管
 * 「必填 + 长度档 + 控制字符」，两者结论一致才允许发请求。
 * 凭据本体（token / accessKey / secretKey）只判必填与长度上限：格式由 CP 权威判。
 */
const tried = ref(false);
const labelValidation = computed(() =>
    validateField("text.required.medium", label.value, { touched: tried.value }),
);
const tokenValidation = computed(() =>
    validateField("text.required.long", token.value, { touched: tried.value }),
);
const accessKeyValidation = computed(() =>
    validateField("text.required.long", accessKey.value, { touched: tried.value }),
);
const secretKeyValidation = computed(() =>
    validateField("text.required.long", secretKey.value, { touched: tried.value }),
);
/** 只校验当前可见分支（token 与 key_pair 互斥）。 */
const submitDisabled = computed(() => {
    if (!labelValidation.value.valid) return true;
    return kind.value === "token"
        ? !tokenValidation.value.valid
        : !(accessKeyValidation.value.valid && secretKeyValidation.value.valid);
});

const selectedWorkspaceLabel = computed(() => {
    const workspace = workspaces.value.find((candidate) => candidate.id === workspaceId.value);
    return workspace
        ? workspaceDisplayName(workspace.id, workspace.name, t("workspace.defaultName"))
        : undefined;
});

/** 调用方锁定作用域时的只读展示。 */
const ownerScopeLabel = computed(() =>
    ownerType.value === "INSTANCE"
        ? t("credentials.ownerInstance")
        : ownerType.value === "WORKSPACE"
          ? t("credentials.ownerWorkspace")
          : t("credentials.ownerUser"),
);

function reset() {
    label.value = "";
    kind.value = "token";
    deliveryTier.value = "lease";
    ownerType.value = props.defaultOwnerType ?? "USER";
    workspaceId.value = props.defaultWorkspaceId ?? "";
    token.value = "";
    accessKey.value = "";
    secretKey.value = "";
    tokenVisible.value = false;
    accessKeyVisible.value = false;
    secretKeyVisible.value = false;
    submitting.value = false;
    serverErrors.value = {};
}

watch(
    () => props.open,
    (open) => {
        if (!open) return;
        reset();
        if (ownerType.value === "WORKSPACE") void ensureWorkspaces();
    },
    { immediate: true },
);

watch(ownerType, (value) => {
    if (value === "WORKSPACE") void ensureWorkspaces();
});

async function ensureWorkspaces() {
    if (workspaces.value.length > 0 || workspacesLoading.value) return;
    workspacesLoading.value = true;
    try {
        workspaces.value = await api.listWorkspaces();
    } catch (e) {
        logger.warn("Failed to load workspaces for the credential owner picker", e);
    } finally {
        workspacesLoading.value = false;
    }
}

/** field rules — one per `FieldRoot.validate`, each a pure function of the value. */
function validateLabel(value: unknown): string | null {
    const raw = typeof value === "string" ? value : "";
    return raw.trim() ? null : t("credentials.errLabelRequired");
}
function validateToken(value: unknown): string | null {
    return typeof value === "string" && value ? null : t("credentials.errTokenRequired");
}
function validateKeyPair(value: unknown): string | null {
    const raw = typeof value === "string" ? value : "";
    return raw ? null : t("credentials.errKeyPairRequired");
}
function validateWorkspace(value: unknown): string | null {
    const raw = typeof value === "string" ? value : "";
    return raw ? null : t("credentials.errWorkspaceRequired");
}

async function submit() {
    tried.value = true;
    if (submitDisabled.value || submitting.value) return;
    submitting.value = true;
    serverErrors.value = {};
    try {
        const created = await store.create({
            label: label.value.trim(),
            kind: kind.value,
            deliveryTier: deliveryTier.value,
            ...(ownerType.value === "WORKSPACE"
                ? { ownerType: ownerType.value, ownerId: workspaceId.value }
                : {}),
            // INSTANCE 层不接受 ownerId（CP normalizeOwnerId 会判 400），只带作用域。
            ...(ownerType.value === "INSTANCE" ? { ownerType: ownerType.value } : {}),
            ...(kind.value === "token"
                ? { token: token.value }
                : { accessKey: accessKey.value, secretKey: secretKey.value }),
        });
        toast.success(t("credentials.createSuccess"));
        emit("created", created);
        emit("close");
    } catch (e) {
        serverErrors.value = { __form: credentialErrorText(e, widenTranslate(t)) };
        if (!(e instanceof ApiError)) {
            logger.warn("Credential create failed", e);
        }
    } finally {
        submitting.value = false;
    }
}
</script>

<template>
    <Dialog :open="open" @update:open="(value: boolean) => !value && emit('close')">
        <DialogContent width="form" data-testid="credentials-create-dialog">
            <DialogHeader>
                <DialogTitle>{{ t("credentials.createTitle") }}</DialogTitle>
                <DialogDescription>{{ t("credentials.createDesc") }}</DialogDescription>
            </DialogHeader>
            <FormRoot class="space-y-4" :errors="serverErrors" @form-submit="submit">
                <FieldRoot name="label" class="space-y-1.5" :validate="validateLabel" required>
                    <FieldLabel class="text-sm font-medium">
                        {{ t("credentials.label") }}
                    </FieldLabel>
                    <FieldControl as-child>
                        <Input
                            v-model="label"
                            data-form-field="text.required.medium"
                            data-testid="credentials-create-label"
                            :maxlength="128"
                            autocomplete="off"
                        />
                    </FieldControl>
                    <FieldError
                        class="text-xs text-destructive"
                        data-testid="credentials-create-label-error"
                    />
                    <p v-if="labelValidation.showError" class="text-xs text-destructive">
                        {{ t(labelValidation.primaryIssue!.messageKey) }}
                    </p>
                </FieldRoot>

                <div class="grid gap-4 sm:grid-cols-2">
                    <FieldRoot name="kind" class="space-y-1.5">
                        <FieldLabel class="text-sm font-medium">
                            {{ t("credentials.kind") }}
                        </FieldLabel>
                        <Select
                            :model-value="kind"
                            @update:model-value="
                                (value) => (kind = String(value) as CredentialKind)
                            "
                        >
                            <SelectTrigger
                                data-testid="credentials-create-kind"
                                class="w-full rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                            >
                                <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem value="token">{{
                                    t("credentials.kindToken")
                                }}</SelectItem>
                                <SelectItem value="key_pair">{{
                                    t("credentials.kindKeyPair")
                                }}</SelectItem>
                            </SelectContent>
                        </Select>
                    </FieldRoot>
                    <FieldRoot name="deliveryTier" class="space-y-1.5">
                        <FieldLabel class="text-sm font-medium">
                            {{ t("credentials.tier") }}
                        </FieldLabel>
                        <Select
                            :model-value="deliveryTier"
                            @update:model-value="
                                (value) => (deliveryTier = String(value) as CredentialDeliveryTier)
                            "
                        >
                            <SelectTrigger
                                data-testid="credentials-create-tier"
                                class="w-full rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                            >
                                <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem value="lease">{{
                                    t("credentials.tierLease")
                                }}</SelectItem>
                                <SelectItem value="reveal">{{
                                    t("credentials.tierReveal")
                                }}</SelectItem>
                            </SelectContent>
                        </Select>
                    </FieldRoot>
                </div>
                <p
                    data-testid="credentials-create-tier-hint"
                    class="rounded-md border border-border/70 bg-muted/30 px-3 py-2 text-xs text-muted-foreground"
                >
                    {{
                        deliveryTier === "lease"
                            ? t("credentials.tierLeaseHint")
                            : t("credentials.tierRevealHint")
                    }}
                </p>

                <div class="grid gap-4 sm:grid-cols-2">
                    <FieldRoot name="ownerType" class="space-y-1.5">
                        <FieldLabel class="text-sm font-medium">
                            {{ t("credentials.owner") }}
                        </FieldLabel>
                        <p
                            v-if="props.defaultOwnerType"
                            data-testid="credentials-create-owner-locked"
                            class="rounded-md border border-border bg-muted/30 px-2 py-1.5 text-sm"
                        >
                            {{ ownerScopeLabel }}
                        </p>
                        <Select
                            v-else
                            :model-value="ownerType"
                            @update:model-value="
                                (value) => (ownerType = String(value) as CredentialOwnerType)
                            "
                        >
                            <SelectTrigger
                                data-testid="credentials-create-owner"
                                class="w-full rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                            >
                                <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem value="USER">{{
                                    t("credentials.ownerUser")
                                }}</SelectItem>
                                <SelectItem value="WORKSPACE">{{
                                    t("credentials.ownerWorkspace")
                                }}</SelectItem>
                            </SelectContent>
                        </Select>
                    </FieldRoot>
                    <FieldRoot
                        v-if="ownerType === 'WORKSPACE'"
                        name="workspaceId"
                        class="space-y-1.5"
                        :validate="validateWorkspace"
                        required
                    >
                        <FieldLabel class="text-sm font-medium">
                            {{ t("credentials.ownerWorkspaceSelect") }}
                        </FieldLabel>
                        <Select
                            :model-value="workspaceId"
                            :disabled="workspacesLoading"
                            @update:model-value="(value) => (workspaceId = String(value))"
                        >
                            <SelectTrigger
                                data-testid="credentials-create-workspace"
                                class="w-full rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                            >
                                <SelectValue :placeholder="selectedWorkspaceLabel ?? '—'" />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem v-for="ws in workspaces" :key="ws.id" :value="ws.id">
                                    {{
                                        workspaceDisplayName(
                                            ws.id,
                                            ws.name,
                                            t("workspace.defaultName"),
                                        )
                                    }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                        <FieldError
                            class="text-xs text-destructive"
                            data-testid="credentials-create-workspace-error"
                        />
                    </FieldRoot>
                </div>

                <FieldRoot
                    v-if="kind === 'token'"
                    name="token"
                    class="space-y-1.5"
                    :validate="validateToken"
                    required
                >
                    <FieldLabel class="text-sm font-medium">
                        {{ t("credentials.token") }}
                    </FieldLabel>
                    <div class="flex items-center gap-2">
                        <FieldControl as-child>
                            <Input
                                v-model="token"
                                data-form-field="text.required.long"
                                data-testid="credentials-create-token"
                                :type="tokenVisible ? 'text' : 'password'"
                                autocomplete="off"
                            />
                        </FieldControl>
                        <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            data-testid="credentials-create-token-toggle"
                            :aria-label="
                                tokenVisible
                                    ? t('credentials.hideValue')
                                    : t('credentials.showValue')
                            "
                            @click="tokenVisible = !tokenVisible"
                        >
                            <EyeOff v-if="tokenVisible" aria-hidden="true" />
                            <Eye v-else aria-hidden="true" />
                        </Button>
                    </div>
                    <FieldError
                        class="text-xs text-destructive"
                        data-testid="credentials-create-token-error"
                    />
                    <p v-if="tokenValidation.showError" class="text-xs text-destructive">
                        {{ t(tokenValidation.primaryIssue!.messageKey) }}
                    </p>
                </FieldRoot>
                <template v-else>
                    <FieldRoot
                        name="accessKey"
                        class="space-y-1.5"
                        :validate="validateKeyPair"
                        required
                    >
                        <FieldLabel class="text-sm font-medium">
                            {{ t("credentials.accessKey") }}
                        </FieldLabel>
                        <div class="flex items-center gap-2">
                            <FieldControl as-child>
                                <Input
                                    v-model="accessKey"
                                    data-form-field="text.required.long"
                                    data-testid="credentials-create-access-key"
                                    :type="accessKeyVisible ? 'text' : 'password'"
                                    autocomplete="off"
                                />
                            </FieldControl>
                            <Button
                                type="button"
                                variant="ghost"
                                size="icon-sm"
                                data-testid="credentials-create-access-key-toggle"
                                :aria-label="
                                    accessKeyVisible
                                        ? t('credentials.hideValue')
                                        : t('credentials.showValue')
                                "
                                @click="accessKeyVisible = !accessKeyVisible"
                            >
                                <EyeOff v-if="accessKeyVisible" aria-hidden="true" />
                                <Eye v-else aria-hidden="true" />
                            </Button>
                        </div>
                        <FieldError
                            class="text-xs text-destructive"
                            data-testid="credentials-create-access-key-error"
                        />
                        <p v-if="accessKeyValidation.showError" class="text-xs text-destructive">
                            {{ t(accessKeyValidation.primaryIssue!.messageKey) }}
                        </p>
                    </FieldRoot>
                    <FieldRoot
                        name="secretKey"
                        class="space-y-1.5"
                        :validate="validateKeyPair"
                        required
                    >
                        <FieldLabel class="text-sm font-medium">
                            {{ t("credentials.secretKey") }}
                        </FieldLabel>
                        <div class="flex items-center gap-2">
                            <FieldControl as-child>
                                <Input
                                    v-model="secretKey"
                                    data-form-field="text.required.long"
                                    data-testid="credentials-create-secret-key"
                                    :type="secretKeyVisible ? 'text' : 'password'"
                                    autocomplete="off"
                                />
                            </FieldControl>
                            <Button
                                type="button"
                                variant="ghost"
                                size="icon-sm"
                                data-testid="credentials-create-secret-key-toggle"
                                :aria-label="
                                    secretKeyVisible
                                        ? t('credentials.hideValue')
                                        : t('credentials.showValue')
                                "
                                @click="secretKeyVisible = !secretKeyVisible"
                            >
                                <EyeOff v-if="secretKeyVisible" aria-hidden="true" />
                                <Eye v-else aria-hidden="true" />
                            </Button>
                        </div>
                        <FieldError
                            class="text-xs text-destructive"
                            data-testid="credentials-create-secret-key-error"
                        />
                        <p v-if="secretKeyValidation.showError" class="text-xs text-destructive">
                            {{ t(secretKeyValidation.primaryIssue!.messageKey) }}
                        </p>
                    </FieldRoot>
                </template>

                <p
                    v-if="serverErrors.__form"
                    data-testid="credentials-create-error"
                    class="rounded-md border border-destructive/30 bg-background px-3 py-2 text-sm text-destructive"
                >
                    {{ serverErrors.__form }}
                </p>

                <DialogFooter>
                    <Button
                        type="button"
                        variant="outline"
                        data-testid="credentials-create-cancel"
                        @click="emit('close')"
                    >
                        {{ t("credentials.cancel") }}
                    </Button>
                    <Button
                        type="submit"
                        data-testid="credentials-create-submit"
                        :disabled="submitting || (tried && submitDisabled)"
                    >
                        <LoaderCircle v-if="submitting" aria-hidden="true" />
                        {{ submitting ? t("credentials.creating") : t("credentials.createSubmit") }}
                    </Button>
                </DialogFooter>
            </FormRoot>
        </DialogContent>
    </Dialog>
</template>
