<script setup lang="ts">
import { computed, ref } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import Dialog from "../../ui/dialog/Dialog.vue";
import DialogContent from "../../ui/dialog/DialogContent.vue";
import DialogDescription from "../../ui/dialog/DialogDescription.vue";
import DialogTitle from "../../ui/dialog/DialogTitle.vue";
import ConnectionResourceLimits from "../ConnectionResourceLimits.vue";
import ProviderCredentialSource from "../ProviderCredentialSource.vue";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../../ui/select";
import { Button } from "../../ui/button";
import { formatApiType } from "../../../lib/apiTypeLabels";
import type { CredentialSummary } from "../../../types";
import type {
    ApiTypeOperation,
    ProviderConnection,
    ProviderDefinition,
    ProviderProxySelection,
} from "../../../types/providerConnection";
import type { ConnectionTypeImpact } from "../../../services/providerConnectionService";
import { templateKey, type TemplateOption } from "../../../services/apiRequestTemplates";
import {
    adapterLabel,
    providerProxyOptions,
    templateOptionLabel,
    type ProviderHubDiscoveryOption,
} from "./providerHubDisplay";

export interface ProviderConnectionFormModel {
    label: string;
    apiKey: string;
    credentialId: string;
    baseUrl: string;
    connectionKey: string;
    modelDiscovery: ProviderDefinition["modelDiscovery"];
    modelDiscoveryUrl: string;
    manualModels: string;
    apiType: string;
    proxySelection: ProviderProxySelection;
}

export interface ProviderResourceLimitsDraft {
    maxInflight: number | null;
    maxQueue: number | null;
    windowTokenBudget: number | null;
    windowSeconds: number | null;
    modelLimits: Array<{
        provider: string;
        model: string;
        maxInflight?: number | null;
        windowTokenBudget?: number | null;
        windowSeconds?: number | null;
    }>;
}

interface Props {
    open: boolean;
    selectedProvider: ProviderDefinition | null;
    editingConnection: ProviderConnection | null;
    readonly: boolean;
    form: ProviderConnectionFormModel;
    formScopeLabel: string;
    formOperation?: ApiTypeOperation;
    formTemplates: TemplateOption[];
    discoveryOptions: ProviderHubDiscoveryOption[];
    discoveryLabel: string;
    credentialChoice: "keep" | "bind" | "inline";
    credentialOptions: CredentialSummary[];
    credentialsLoading: boolean;
    credentialsError: string;
    typeImpact: ConnectionTypeImpact | null;
    confirmedTypeChange: boolean;
    targetDefaultKey: string;
    saving: boolean;
    verifyingForm: boolean;
    pullingModels: boolean;
    pulledModelCount: number;
    modelsError: boolean;
    modelDiscoveryFallbackUrl: string;
    modelDiscoveryUrlState: ReturnType<
        typeof import("../../../services/providerConnectionService").inspectModelDiscoveryUrl
    >;
}

const props = defineProps<Props>();

const emit = defineEmits<{
    "update:open": [open: boolean];
    close: [];
    save: [];
    "verify-only": [];
    "pull-models": [];
    "update:form": [field: keyof ProviderConnectionFormModel, value: string];
    "update:api-type": [value: string];
    "update:target-default-key": [value: string];
    "update:confirmed-type-change": [value: boolean];
    "update:credential-choice": [value: "keep" | "bind" | "inline"];
    "update:limits": [limits: ProviderResourceLimitsDraft | null];
}>();

const t = useT();
const limitsRef = ref<InstanceType<typeof ConnectionResourceLimits> | null>(null);
const proxyOptions = computed(() => providerProxyOptions(widenTranslate(t)));

function setField(field: keyof ProviderConnectionFormModel, value: string) {
    emit("update:form", field, value);
}

defineExpose({
    limitsHasError: () => limitsRef.value?.hasError ?? false,
});
</script>

<template>
    <Dialog
        v-if="props.open && props.selectedProvider"
        :open="true"
        @update:open="(value) => emit('update:open', value)"
    >
        <DialogContent
            data-testid="provider-connection-modal"
            width="config"
            :show-close-button="false"
            class="gap-0 overflow-hidden p-0"
        >
            <DialogTitle class="sr-only">
                {{
                    props.editingConnection
                        ? t("settings.providerHub.formManageTitle")
                        : t("settings.providerHub.formConnectTitle")
                }}
            </DialogTitle>
            <DialogDescription class="sr-only">
                {{ t("settings.providerHub.desc") }}
            </DialogDescription>
            <form
                class="max-h-[calc(100vh-8rem)] w-full overflow-y-auto"
                @submit.prevent="emit('save')"
            >
                <header class="flex items-center justify-between border-b px-5 py-4">
                    <h3 class="text-lg font-semibold">
                        {{
                            props.editingConnection
                                ? t("settings.providerHub.formManageTitle")
                                : t("settings.providerHub.formConnectTitle")
                        }}
                    </h3>
                    <button
                        type="button"
                        class="text-2xl leading-none text-muted-foreground transition-colors hover:text-foreground"
                        :aria-label="t('settings.providerHub.close')"
                        @click="emit('close')"
                    >
                        ×
                    </button>
                </header>
                <div class="px-5 py-5">
                    <div class="mb-5">
                        <strong class="block text-sm">{{
                            props.selectedProvider.displayName
                        }}</strong>
                        <span class="text-xs text-muted-foreground"
                            >{{ adapterLabel(widenTranslate(t), props.selectedProvider) }} ·
                            {{ props.discoveryLabel }} ·
                            {{
                                props.editingConnection
                                    ? formatApiType(
                                          props.editingConnection.apiTypeId,
                                          props.editingConnection.apiTypeVersion,
                                          widenTranslate(t),
                                      )
                                    : formatApiType(
                                          props.selectedProvider.defaultApiType.apiTypeId,
                                          props.selectedProvider.defaultApiType.version,
                                          widenTranslate(t),
                                      )
                            }}</span
                        >
                        <label class="mt-3 block text-xs"
                            >{{ t("common.apiType") }}
                            <Select
                                :model-value="props.form.apiType"
                                @update:model-value="emit('update:api-type', String($event ?? ''))"
                            >
                                <SelectTrigger
                                    data-testid="provider-connection-api-type"
                                    class="mt-1 w-full text-sm"
                                    :aria-label="t('common.apiType')"
                                >
                                    <SelectValue />
                                </SelectTrigger>
                                <SelectContent>
                                    <SelectItem
                                        v-for="pair in props.selectedProvider.supportedApiTypes"
                                        :key="pair.apiTypeId + '@' + pair.version"
                                        :value="pair.apiTypeId + '@' + pair.version"
                                    >
                                        {{
                                            formatApiType(
                                                pair.apiTypeId,
                                                pair.version,
                                                widenTranslate(t),
                                            )
                                        }}
                                    </SelectItem>
                                </SelectContent>
                            </Select>
                        </label>
                        <div
                            v-if="
                                props.selectedProvider.supportedApiTypes.some(
                                    (pair) => pair.capability,
                                )
                            "
                            class="mt-2 flex flex-wrap gap-x-3 gap-y-1 text-xs text-muted-foreground"
                            data-testid="connection-api-type-capabilities"
                        >
                            <span
                                v-for="pair in props.selectedProvider.supportedApiTypes"
                                :key="'cap-' + pair.apiTypeId + '@' + pair.version"
                            >
                                {{ formatApiType(pair.apiTypeId, pair.version, widenTranslate(t)) }}
                                ·
                                {{
                                    pair.capability?.tools
                                        ? t("settings.providerHub.apiTypeToolsSupported")
                                        : t("settings.providerHub.apiTypeToolsUnsupported")
                                }}
                            </span>
                        </div>
                        <div
                            v-if="props.typeImpact"
                            class="mt-3 space-y-2 rounded border p-3 text-xs"
                            data-testid="connection-type-impact"
                        >
                            <p>
                                {{
                                    t("settings.providerHub.typeImpactSummary", {
                                        overrides: props.typeImpact.incompatibleOverrides.reduce(
                                            (sum, item) => sum + item.count,
                                            0,
                                        ),
                                        sessions: props.typeImpact.sessionRebindCount,
                                    })
                                }}
                            </p>
                            <label v-if="props.formOperation === 'chat'" class="block"
                                >{{ t("settings.providerHub.newDefaultTemplate") }}
                                <Select
                                    :model-value="props.targetDefaultKey"
                                    @update:model-value="
                                        emit('update:target-default-key', String($event ?? ''))
                                    "
                                >
                                    <SelectTrigger
                                        class="mt-1 w-full"
                                        :aria-label="t('settings.providerHub.newDefaultTemplate')"
                                    >
                                        <SelectValue
                                            :placeholder="
                                                t('settings.providerHub.chooseCompatible')
                                            "
                                        />
                                    </SelectTrigger>
                                    <SelectContent>
                                        <SelectItem
                                            v-for="item in props.formTemplates"
                                            :key="templateKey(item)"
                                            :value="templateKey(item)"
                                        >
                                            {{ templateOptionLabel(item) }}
                                        </SelectItem>
                                    </SelectContent>
                                </Select>
                            </label>
                            <label class="flex items-center gap-2"
                                ><input
                                    :checked="props.confirmedTypeChange"
                                    type="checkbox"
                                    @change="
                                        emit(
                                            'update:confirmed-type-change',
                                            ($event.target as HTMLInputElement).checked,
                                        )
                                    "
                                />{{ t("settings.providerHub.confirmTypeChange") }}</label
                            >
                        </div>
                    </div>
                    <label class="block">
                        <span class="mb-1.5 block text-xs font-semibold">{{
                            t("settings.providerHub.fieldLabel")
                        }}</span>
                        <input
                            :value="props.form.label"
                            data-testid="provider-connection-form-label"
                            class="w-full rounded-md border bg-background px-3 py-2.5 text-sm outline-none focus:ring-2 focus:ring-primary/30"
                            required
                            maxlength="40"
                            @input="setField('label', ($event.target as HTMLInputElement).value)"
                        />
                    </label>
                    <label class="mt-4 block">
                        <span class="mb-1.5 block text-xs font-semibold">{{
                            t("settings.providerHub.fieldKey")
                        }}</span>
                        <input
                            :value="props.form.connectionKey"
                            data-testid="provider-connection-form-key"
                            class="w-full rounded-md border bg-background px-3 py-2.5 text-sm outline-none focus:ring-2 focus:ring-primary/30"
                            :readonly="Boolean(props.editingConnection)"
                            required
                            maxlength="64"
                            pattern="[a-z0-9]+(?:-[a-z0-9]+)*"
                            :placeholder="t('settings.providerHub.defaultPlaceholder')"
                            @input="
                                setField('connectionKey', ($event.target as HTMLInputElement).value)
                            "
                        />
                        <span class="mt-1.5 block text-xs text-muted-foreground">{{
                            t("settings.providerHub.keyHint")
                        }}</span>
                    </label>
                    <!-- + + （Q1）+ ：密钥来源块搬出行到
                     `ProviderCredentialSource`（ProviderHub 已从 file-size 基线收缩，后续仍只能减不能增）。
                     Q1 修的是**状态分支**：改前按钮无 `v-if`，无密钥也写「替换凭据」⇒ 现按 hasKey 分支。 -->
                    <ProviderCredentialSource
                        v-if="props.selectedProvider.credential.type !== 'none'"
                        :provider="props.selectedProvider"
                        :connection="props.editingConnection"
                        :choice="props.credentialChoice"
                        :api-key="props.form.apiKey"
                        :credential-id="props.form.credentialId"
                        :options="props.credentialOptions"
                        :options-loading="props.credentialsLoading"
                        :options-error="props.credentialsError"
                        @update:choice="emit('update:credential-choice', $event)"
                        @update:api-key="setField('apiKey', $event)"
                        @update:credential-id="setField('credentialId', $event)"
                    />
                    <label v-if="props.selectedProvider.supports.customBaseUrl" class="mt-4 block">
                        <span class="mb-1.5 block text-xs font-semibold"
                            >{{ t("settings.providerHub.fieldBaseUrl") }}
                            <span class="font-normal text-muted-foreground">{{
                                t("settings.providerHub.optional")
                            }}</span></span
                        >
                        <input
                            :value="props.form.baseUrl"
                            class="w-full rounded-md border bg-background px-3 py-2.5 text-sm outline-none focus:ring-2 focus:ring-primary/30"
                            type="url"
                            :placeholder="props.selectedProvider.defaultBaseUrl || 'https://...'"
                            @input="setField('baseUrl', ($event.target as HTMLInputElement).value)"
                        />
                    </label>
                    <p class="mt-4 text-xs text-muted-foreground">
                        {{
                            t("settings.providerHub.formScopeHint", {
                                scope: props.formScopeLabel,
                            })
                        }}
                    </p>
                    <label class="mt-4 block">
                        <span class="mb-1.5 block text-xs font-semibold">{{
                            t("settings.providerHub.fieldDiscovery")
                        }}</span>
                        <Select
                            :model-value="props.form.modelDiscovery"
                            @update:model-value="setField('modelDiscovery', String($event ?? ''))"
                        >
                            <SelectTrigger
                                data-testid="provider-connection-field-discovery"
                                class="mt-1 w-full"
                                :aria-label="t('settings.providerHub.fieldDiscovery')"
                            >
                                <SelectValue>
                                    <span class="truncate">{{ props.discoveryLabel }}</span>
                                </SelectValue>
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem
                                    v-for="option in props.discoveryOptions"
                                    :key="option.value"
                                    :value="option.value"
                                    :data-testid="`provider-connection-discovery-option-${option.value}`"
                                >
                                    {{ option.label }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                        <span class="mt-1.5 block text-xs text-muted-foreground">{{
                            t("settings.providerHub.discoveryHint")
                        }}</span>
                        <!-- 卡面实测「这一栏只有下拉与说明，没有任何拉取动作」。
                         拉取能力本来就在（`loadModels()` → `GET /models` → `modelCatalogs`/`modelsError`），
                         这里把出口接上，并把**条数**与**错误态**就地读回：条数走同一份目录、
                         失败落既有 `modelsError` 文案。零新增叶子键，标签复用既有刷新文案。 -->
                        <div class="mt-1.5 flex flex-wrap items-center gap-2">
                            <Button
                                type="button"
                                size="sm"
                                variant="outline"
                                data-testid="provider-model-discovery-pull"
                                :disabled="props.pullingModels"
                                @click="emit('pull-models')"
                            >
                                {{ t("common.refresh") }}
                            </Button>
                            <span
                                v-if="props.modelsError"
                                data-testid="provider-model-discovery-pull-error"
                                class="text-xs text-destructive"
                                >{{ t("settings.providerHub.modelsError") }}</span
                            >
                            <span
                                v-else
                                data-testid="provider-model-discovery-pull-count"
                                class="text-xs text-muted-foreground"
                                >{{ t("settings.providerHub.models") }} ·
                                {{ props.pulledModelCount }}</span
                            >
                        </div>
                    </label>
                    <label
                        v-if="
                            props.form.modelDiscovery === 'remote-models' ||
                            props.form.modelDiscovery === 'auto'
                        "
                        class="mt-4 block"
                    >
                        <span class="mb-1.5 block text-xs font-semibold"
                            >{{ t("settings.providerHub.fieldModelDiscoveryUrl") }}
                            <span class="font-normal text-muted-foreground">{{
                                t("settings.providerHub.optional")
                            }}</span></span
                        >
                        <input
                            :value="props.form.modelDiscoveryUrl"
                            data-testid="provider-connection-model-discovery-url"
                            data-form-field="provider.modelDiscoveryUrl"
                            class="w-full rounded-md border bg-background px-3 py-2.5 text-sm outline-none focus:ring-2 focus:ring-primary/30"
                            type="url"
                            :placeholder="props.modelDiscoveryFallbackUrl || 'https://...'"
                            @input="
                                setField(
                                    'modelDiscoveryUrl',
                                    ($event.target as HTMLInputElement).value,
                                )
                            "
                        />
                        <span
                            v-if="props.modelDiscoveryFallbackUrl"
                            class="mt-1.5 block text-xs text-muted-foreground"
                            data-testid="provider-model-discovery-url-fallback"
                        >
                            {{
                                t("settings.providerHub.modelDiscoveryUrlHint", {
                                    url: props.modelDiscoveryFallbackUrl,
                                })
                            }}
                        </span>
                        <span
                            v-if="props.modelDiscoveryUrlState.kind === 'invalid'"
                            class="mt-1.5 block text-xs text-destructive"
                            data-testid="provider-model-discovery-url-invalid"
                        >
                            {{ t("settings.providerHub.modelDiscoveryUrlInvalid") }}
                        </span>
                        <span
                            v-else-if="props.modelDiscoveryUrlState.kind === 'cross-origin'"
                            class="mt-1.5 block text-xs text-amber-600 dark:text-amber-400"
                            data-testid="provider-model-discovery-url-cross-origin"
                        >
                            {{ t("settings.providerHub.modelDiscoveryUrlCrossOrigin") }}
                        </span>
                        <span
                            v-if="
                                props.form.modelDiscoveryUrl.trim() &&
                                props.modelDiscoveryUrlState.kind !== 'invalid'
                            "
                            class="mt-1.5 block text-xs text-amber-600 dark:text-amber-400"
                            data-testid="provider-model-discovery-url-unsupported"
                        >
                            {{ t("settings.providerHub.modelDiscoveryUrlUnsupported") }}
                        </span>
                    </label>
                    <!-- 连接级出网代理只有 system / direct 两档；系统未配置代理时
                     system 等价直连。PAC、认证与自建代理注册表属于后 MVP，不在本表单出现。 -->
                    <fieldset class="mt-4" data-testid="provider-proxy-selection">
                        <legend class="mb-1.5 block text-xs font-semibold">
                            {{ t("settings.providerHub.fieldProxySelection") }}
                        </legend>
                        <div class="flex flex-wrap gap-2">
                            <label
                                v-for="option in proxyOptions"
                                :key="option.value"
                                class="flex cursor-pointer items-center gap-2 rounded-md border bg-background px-3 py-2 text-sm"
                                :class="
                                    props.form.proxySelection === option.value
                                        ? 'border-primary'
                                        : ''
                                "
                            >
                                <input
                                    type="radio"
                                    name="provider-proxy-selection"
                                    :value="option.value"
                                    :checked="props.form.proxySelection === option.value"
                                    :disabled="props.readonly"
                                    :data-testid="`provider-proxy-${option.value}`"
                                    class="size-3.5 accent-primary"
                                    @change="setField('proxySelection', option.value)"
                                />
                                <span>{{ option.label }}</span>
                            </label>
                        </div>
                        <p class="mt-1.5 text-xs text-muted-foreground">
                            {{ t("settings.providerHub.proxySelectionHint") }}
                        </p>
                    </fieldset>
                    <!--  Resource Governor：连接级限额（只在编辑已有连接时出现；
                     无编辑权限时组件自身只读，保存时随 PATCH 一起提交）。 -->
                    <ConnectionResourceLimits
                        ref="limitsRef"
                        class="mt-4"
                        :connection="props.editingConnection"
                        :readonly="props.readonly"
                        @update:limits="emit('update:limits', $event)"
                    />
                    <label
                        v-if="
                            props.form.modelDiscovery === 'manual' ||
                            props.form.modelDiscovery === 'auto'
                        "
                        class="mt-4 block"
                    >
                        <span class="mb-1.5 block text-xs font-semibold">{{
                            t("settings.providerHub.fieldManualModels")
                        }}</span>
                        <textarea
                            :value="props.form.manualModels"
                            class="min-h-20 w-full rounded-md border bg-background px-3 py-2.5 text-sm outline-none focus:ring-2 focus:ring-primary/30"
                            :placeholder="t('settings.providerHub.manualModelsPlaceholder')"
                            @input="
                                setField(
                                    'manualModels',
                                    ($event.target as HTMLTextAreaElement).value,
                                )
                            "
                        />
                    </label>
                </div>
                <footer class="flex justify-end gap-2 border-t bg-muted/30 px-5 py-3.5">
                    <!--  P2（ui-1 请求代做，卡归 ui-1）：连接弹窗的取消/提交补稳定 testid，
                     让 e2e 不必靠文案或 button[type=submit] 定位（文案会随 locale 变）。 -->
                    <button
                        type="button"
                        data-testid="provider-connection-cancel"
                        class="rounded-md border px-3.5 py-2 text-xs text-muted-foreground transition-colors hover:border-primary hover:text-foreground"
                        @click="emit('close')"
                    >
                        {{ t("settings.providerHub.cancel") }}
                    </button>
                    <button
                        type="button"
                        data-testid="provider-connection-verify-only"
                        class="rounded-md border px-3.5 py-2 text-xs text-muted-foreground transition-colors hover:border-primary hover:text-foreground disabled:opacity-50"
                        :disabled="props.saving || props.verifyingForm"
                        @click="emit('verify-only')"
                    >
                        {{
                            props.verifyingForm
                                ? t("settings.providerHub.verifying")
                                : t("settings.providerHub.verify")
                        }}
                    </button>
                    <button
                        type="submit"
                        data-testid="provider-connection-submit"
                        class="rounded-md bg-primary px-3.5 py-2 text-xs font-semibold text-primary-foreground transition-opacity hover:opacity-90 disabled:opacity-50"
                        :disabled="props.saving"
                    >
                        {{ props.saving ? t("settings.providerHub.saving") : t("common.save") }}
                    </button>
                </footer>
            </form>
        </DialogContent>
    </Dialog>
</template>
