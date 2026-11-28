<script setup lang="ts">
/**
 * task-1402（Q1）+ task-1401（P2）：连接弹窗的「密钥来源」块。
 *
 * <p><b>为什么搬出行</b>：`ProviderHub.vue` 的行数与字节**正好等于** `file-size-baseline.json`
 * 的基线（2832 / 146240），ratchet 只许变小，且超 error 阈值的条目 `--write-baseline` 一律拒写
 * （`E_ABSORB_OVER_ERROR`）。本仓既定解法＝「搬出行 + 同目录兄弟组件」
 * （先例：`ApiTypeDetail.vue`、`ProviderConnectionDiscriminator.vue`、`providerHubUx.ts`）。</p>
 *
 * <p><b>Q1 的根因是状态分支，不是文案</b>：改前那颗按钮**没有任何 `v-if`**，只要编辑已有连接
 * 就无条件显示「替换凭据」，与该连接到底有没有密钥无关；而它做的事是 `choice = "inline"`
 * （语义＝新建一份）⇒ 用户看到「未配置 + 替换凭据」同屏。这里按状态分支：
 * 无密钥 ⇒ `addKey`，有密钥 ⇒ `credentialReplace`。testid 保持 `provider-credential-replace`
 * （`ProviderHub.spec.ts:559/:1345` 两处 `trigger("click")` 依赖它）。</p>
 *
 * <p><b>候选凭据由父组件取、这里只收 props</b>：详情卡的凭据 label 要同一份列表
 * （`detailCredential`）。取数留在一处 ⇒ 一个来源两处消费，不在子组件另发一次请求。</p>
 *
 * <p><b>词条只改值、不加键</b>：新增叶子键要同步 `settings.shards.json` 与
 * `scripts/i18n-key-baseline.json`（两者都在本批写域之外，且 `i18nShards.spec.ts` 会把
 * 「运行时多出的键」直接判红）⇒ 本卡全部文案复用既有键，术语统一走**改值**。</p>
 */
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { Button } from "../ui/button";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../ui/select";
import { createProviderHubLabels } from "./providerHubUx";
import type { CredentialSummary } from "../../types";
import type { ProviderConnection, ProviderDefinition } from "../../types/providerConnection";

type CredentialChoice = "keep" | "bind" | "inline";

const props = defineProps<{
    provider: ProviderDefinition;
    /** 被编辑的连接；新建态为 null。 */
    connection: ProviderConnection | null;
    choice: CredentialChoice;
    apiKey: string;
    credentialId: string;
    /** 该作用域下的候选凭据（父组件一次取数）。 */
    options: CredentialSummary[];
    optionsLoading: boolean;
    /** 候选凭据加载失败原文；空串 = 无错误。 */
    optionsError: string;
    readonly?: boolean;
    /** task-1470：内联密钥独立保存进行中。 */
    saving?: boolean;
}>();

const emit = defineEmits<{
    "update:choice": [value: CredentialChoice];
    "update:apiKey": [value: string];
    "update:credentialId": [value: string];
    "save-key": [];
}>();

const { t } = useI18n();
const { credentialOptionLabel } = createProviderHubLabels(t);

const selectedCredential = computed<CredentialSummary | null>(
    () => props.options.find((item) => item.id === props.credentialId) ?? null,
);
const hasOptions = computed(() => props.options.length > 0);
const credentialPlaceholder = computed(() => {
    if (props.optionsLoading) return t("settings.providerHub.credentialLoading");
    return hasOptions.value
        ? t("settings.providerHub.credentialSelectPlaceholder")
        : t("settings.providerHub.credentialNoOptionsPlaceholder");
});
const boundCredential = computed<CredentialSummary | null>(() => {
    const linkedId = props.connection?.credentialId ?? "";
    if (!linkedId) return null;
    return props.options.find((item) => item.id === linkedId) ?? null;
});

/** Q1：按钮语义始终是「开始填一份新密钥」，所以文案跟着「有没有密钥」分支。 */
const actionLabel = computed(() =>
    props.connection?.hasKey
        ? t("settings.providerHub.credentialReplace")
        : t("settings.providerHub.addKey"),
);

function beginReplacement() {
    if (props.readonly) return;
    emit("update:choice", "inline");
    emit("update:apiKey", "");
}

function chooseInlineMode() {
    if (props.readonly) return;
    emit("update:choice", "inline");
    emit("update:credentialId", "");
}

function chooseBindMode() {
    if (props.readonly) return;
    emit("update:choice", "bind");
    emit("update:apiKey", "");
}

function pickCredential(value: unknown) {
    emit("update:credentialId", String(value ?? ""));
}

function onApiKeyInput(event: Event) {
    emit("update:apiKey", (event.target as HTMLInputElement).value);
}
</script>

<template>
    <div class="mt-4" data-testid="provider-credential-source">
        <span class="mb-1.5 block text-xs font-semibold">{{
            t("settings.providerHub.fieldCredentialSource")
        }}</span>
        <div
            v-if="connection && choice === 'keep'"
            class="rounded-md border bg-muted/30 px-3 py-2.5"
            data-testid="provider-credential-current"
        >
            <p class="text-xs text-muted-foreground">
                {{ t("settings.providerHub.credentialCurrent") }}
            </p>
            <p
                v-if="boundCredential"
                class="mt-0.5 break-all font-mono text-xs"
                data-testid="provider-credential-current-value"
            >
                {{ credentialOptionLabel(boundCredential) }}
            </p>
            <p
                v-else-if="connection.credentialId"
                class="mt-0.5 break-all font-mono text-xs"
                data-testid="provider-credential-current-unresolved"
            >
                {{ t("settings.providerHub.credentialUnresolved") }}
            </p>
            <p
                v-else-if="connection.hasKey"
                class="mt-0.5 text-xs"
                data-testid="provider-credential-current-saved"
            >
                {{ t("settings.providerHub.credentialConfigured") }}
            </p>
            <p v-else class="mt-0.5 text-xs" data-testid="provider-credential-current-missing">
                {{ t("settings.providerHub.credentialMissing") }}
            </p>
            <p
                v-if="boundCredential?.status === 'disabled'"
                class="mt-1 text-xs text-amber-600 dark:text-amber-400"
                data-testid="provider-credential-current-disabled"
            >
                {{ t("settings.providerHub.credentialDisabledWarning") }}
            </p>
            <Button
                type="button"
                variant="outline"
                size="sm"
                class="mt-2"
                data-testid="provider-credential-replace"
                :disabled="readonly"
                @click="beginReplacement"
            >
                {{ actionLabel }}
            </Button>
        </div>
        <template v-else>
            <div class="flex flex-wrap gap-2">
                <Button
                    type="button"
                    size="sm"
                    :variant="choice === 'inline' ? 'default' : 'outline'"
                    :disabled="readonly"
                    data-testid="provider-credential-mode-inline"
                    @click="chooseInlineMode"
                >
                    {{ t("settings.providerHub.credentialInlineMode") }}
                </Button>
                <Button
                    type="button"
                    size="sm"
                    :variant="choice === 'bind' ? 'default' : 'outline'"
                    :disabled="readonly"
                    data-testid="provider-credential-mode-bind"
                    @click="chooseBindMode"
                >
                    {{ t("settings.providerHub.credentialBindMode") }}
                </Button>
            </div>
            <div v-if="choice === 'bind'" class="mt-2 space-y-2">
                <p
                    v-if="optionsLoading"
                    class="text-xs text-muted-foreground"
                    data-testid="provider-credential-loading"
                >
                    {{ t("settings.providerHub.credentialLoading") }}
                </p>
                <p
                    v-else-if="optionsError"
                    class="text-xs text-destructive"
                    data-testid="provider-credential-error"
                >
                    {{ optionsError }}
                </p>
                <p
                    v-else-if="!hasOptions"
                    class="text-xs text-muted-foreground"
                    data-testid="provider-credential-empty"
                >
                    {{ t("settings.providerHub.credentialEmpty") }}
                </p>
                <Select
                    :model-value="credentialId"
                    :disabled="readonly || optionsLoading || !hasOptions"
                    @update:model-value="pickCredential"
                >
                    <SelectTrigger
                        data-testid="provider-credential-select"
                        class="w-full"
                        :aria-label="t('settings.providerHub.fieldCredentialSource')"
                    >
                        <SelectValue :placeholder="credentialPlaceholder" />
                    </SelectTrigger>
                    <SelectContent v-if="hasOptions">
                        <SelectItem
                            v-for="option in props.options"
                            :key="option.id"
                            :value="option.id"
                            :data-testid="'provider-credential-option-' + option.id"
                        >
                            {{ credentialOptionLabel(option) }}
                        </SelectItem>
                    </SelectContent>
                </Select>
                <p
                    v-if="selectedCredential?.status === 'disabled'"
                    class="text-xs text-amber-600 dark:text-amber-400"
                    data-testid="provider-credential-disabled"
                >
                    {{ t("settings.providerHub.credentialDisabledWarning") }}
                </p>
            </div>
            <div v-else class="mt-2">
                <div class="flex flex-col gap-2 sm:flex-row sm:items-center">
                    <input
                        :value="apiKey"
                        data-testid="provider-credential-api-key"
                        class="min-w-0 flex-1 rounded-md border bg-background px-3 py-2.5 text-sm outline-none focus:ring-2 focus:ring-primary/30"
                        type="password"
                        :readonly="readonly"
                        :placeholder="
                            provider.credential.placeholder || t('settings.providerHub.optional')
                        "
                        @input="onApiKeyInput"
                    />
                    <div class="flex flex-col gap-1 sm:shrink-0 sm:flex-row sm:items-center">
                        <Button
                            type="button"
                            size="sm"
                            class="w-full sm:w-auto"
                            data-testid="provider-credential-save-key"
                            :disabled="readonly || saving || !apiKey.trim()"
                            @click="emit('save-key')"
                        >
                            {{ t("settings.providerHub.saveKey") }}
                        </Button>
                        <span v-if="saving" class="text-xs text-muted-foreground">
                            {{ t("common.saving") }}
                        </span>
                    </div>
                </div>
                <span class="mt-1.5 block text-xs text-muted-foreground">{{
                    t("settings.providerHub.credentialInlineHint")
                }}</span>
            </div>
        </template>
    </div>
</template>
