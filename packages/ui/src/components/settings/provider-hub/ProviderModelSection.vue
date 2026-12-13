<script setup lang="ts">
import { useT, widenTranslate } from "@/i18n/useT";
import { DisclosureChevron } from "../../ui/disclosure";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../../ui/select";
import type { ModelPricing } from "../../../types/provider";
import type { ProviderConnection } from "../../../types/providerConnection";
import { templateKey, type TemplateOption } from "../../../services/apiRequestTemplates";
import {
    formatModalities,
    formatPricing,
    formatTokenCount,
    templateOptionLabel,
} from "./providerHubDisplay";

export interface ProviderModelSectionState {
    expandedModel: string | null;
    isDefaultConnectionActive: boolean;
    savingDefault: boolean;
    savingParams: boolean;
    bindingBusy: boolean;
    readonly: boolean;
}

export interface ProviderModelParamsDraft {
    maxTokens: string | number;
    temperature: string | number;
    timeout: string | number;
}

export interface ProviderModelLookup {
    discoveryLabelOf: (mode: ProviderConnection["modelDiscovery"]) => string;
    modelsError: boolean;
    displayModels: string[];
    activeModelDetails: Record<
        string,
        {
            inputModalities?: string[];
            outputModalities?: string[];
            contextWindowTokens?: number;
            maxOutputTokens?: number;
            pricing?: ModelPricing;
        }
    >;
    orphanModels: string[];
    orphanNotice: string;
    isDefaultModel: (model: string) => boolean;
    isDriftedDefaultModel: (model: string) => boolean;
    currentModelKey: (model: string) => string;
    modelTemplateLabel: (model: string) => string;
}

export interface ProviderModelCatalog {
    activeConnection: ProviderConnection;
}

export interface ProviderModelBindingSource {
    activeTemplates: TemplateOption[];
    paramDrafts: Record<string, ProviderModelParamsDraft>;
}

const props = defineProps<{
    state: ProviderModelSectionState;
    lookup: ProviderModelLookup;
    catalog: ProviderModelCatalog;
    binding: ProviderModelBindingSource;
}>();

const emit = defineEmits<{
    toggle: [model: string];
    "set-default": [model: string];
    "save-params": [model: string];
    "save-binding": [model: string, value: string];
    "update-param": [model: string, field: keyof ProviderModelParamsDraft, value: string | number];
}>();

const t = useT();
</script>

<template>
    <section data-testid="provider-connection-models" class="border-t pt-4">
        <!-- 模型区标题即「模型」，请求模板与参数配置地位相同（两个平级块）。 -->
        <h5 class="text-sm font-semibold">
            {{ t("settings.providerHub.models") }}
        </h5>
        <p class="mt-1 text-xs text-muted-foreground">
            {{
                t("settings.providerHub.modelDiscovery", {
                    mode: props.lookup.discoveryLabelOf(
                        props.catalog.activeConnection.modelDiscovery,
                    ),
                })
            }}
        </p>
        <p v-if="props.lookup.modelsError" class="mt-2 text-xs text-destructive">
            {{ t("settings.providerHub.modelsError") }}
        </p>
        <ul v-if="props.lookup.displayModels.length" class="mt-2 divide-y">
            <li
                v-for="model in props.lookup.displayModels"
                :key="model"
                class="py-2 text-xs"
                :data-testid="`provider-model-${model}`"
            >
                <div class="flex flex-wrap items-center justify-between gap-2">
                    <button
                        type="button"
                        class="flex min-w-0 items-center gap-2 rounded text-left outline-none focus-visible:ring-2 focus-visible:ring-primary/30"
                        :aria-expanded="props.state.expandedModel === model"
                        @click="emit('toggle', model)"
                    >
                        <DisclosureChevron :expanded="props.state.expandedModel === model" />
                        <span class="break-all font-medium">{{ model }}</span>
                        <span
                            v-if="props.lookup.isDefaultModel(model)"
                            class="rounded bg-primary/10 px-1.5 py-0.5 text-xs font-semibold text-primary"
                            >{{ t("settings.providerHub.badgeDefault") }}</span
                        >
                        <span
                            v-if="props.lookup.isDriftedDefaultModel(model)"
                            class="rounded bg-amber-100 px-1.5 py-0.5 text-xs font-semibold text-amber-700"
                            >{{ t("settings.providerHub.driftBadge") }}</span
                        >
                    </button>
                    <!-- 默认连接的其余模型：就地设定为层默认模型 -->
                    <button
                        v-if="
                            props.state.isDefaultConnectionActive &&
                            !props.lookup.isDefaultModel(model)
                        "
                        class="rounded-md border px-2 py-1 text-xs text-muted-foreground transition-colors hover:border-primary hover:text-foreground disabled:opacity-50"
                        :disabled="props.state.readonly || props.state.savingDefault"
                        :data-testid="`provider-model-default-${model}`"
                        @click="emit('set-default', model)"
                    >
                        {{ t("settings.providerHub.setAsDefault") }}
                    </button>
                </div>
                <!-- 展开区：模型详情+ 请求模板 / 参数配置两个平级块 -->
                <div
                    v-if="props.state.expandedModel === model"
                    class="mt-2 space-y-3 rounded-md border bg-muted/20 p-3"
                >
                    <dl
                        class="grid grid-cols-2 gap-x-4 gap-y-1.5 sm:grid-cols-3"
                        :data-testid="`provider-model-detail-${model}`"
                    >
                        <div>
                            <dt class="text-muted-foreground">
                                {{ t("settings.providerHub.detailInput") }}
                            </dt>
                            <dd>
                                {{
                                    formatModalities(
                                        widenTranslate(t),
                                        props.lookup.activeModelDetails[model]?.inputModalities,
                                    )
                                }}
                            </dd>
                        </div>
                        <div>
                            <dt class="text-muted-foreground">
                                {{ t("settings.providerHub.detailOutput") }}
                            </dt>
                            <dd>
                                {{
                                    formatModalities(
                                        widenTranslate(t),
                                        props.lookup.activeModelDetails[model]?.outputModalities,
                                    )
                                }}
                            </dd>
                        </div>
                        <div>
                            <dt class="text-muted-foreground">
                                {{ t("settings.providerHub.detailContext") }}
                            </dt>
                            <dd>
                                {{
                                    formatTokenCount(
                                        widenTranslate(t),
                                        props.lookup.activeModelDetails[model]?.contextWindowTokens,
                                    )
                                }}
                            </dd>
                        </div>
                        <div>
                            <dt class="text-muted-foreground">
                                {{ t("settings.providerHub.detailMaxOutput") }}
                            </dt>
                            <dd>
                                {{
                                    formatTokenCount(
                                        widenTranslate(t),
                                        props.lookup.activeModelDetails[model]?.maxOutputTokens,
                                    )
                                }}
                            </dd>
                        </div>
                        <div class="col-span-2">
                            <dt class="text-muted-foreground">
                                {{ t("settings.providerHub.detailPricing") }}
                            </dt>
                            <dd>
                                {{
                                    formatPricing(
                                        widenTranslate(t),
                                        props.lookup.activeModelDetails[model]?.pricing,
                                    )
                                }}
                            </dd>
                        </div>
                    </dl>
                    <div v-if="props.catalog.activeConnection.operation === 'chat'">
                        <h6 class="mb-1 text-xs font-semibold text-muted-foreground">
                            {{ t("settings.providerHub.requestTemplate") }}
                        </h6>
                        <Select
                            :model-value="props.lookup.currentModelKey(model) || '__inherit__'"
                            :disabled="props.state.readonly || props.state.bindingBusy"
                            @update:model-value="
                                emit(
                                    'save-binding',
                                    model,
                                    String($event ?? '') === '__inherit__'
                                        ? ''
                                        : String($event ?? ''),
                                )
                            "
                        >
                            <SelectTrigger
                                class="w-full max-w-full"
                                :aria-label="
                                    t('settings.providerHub.modelTemplateAria', {
                                        model,
                                    })
                                "
                            >
                                <SelectValue>{{
                                    props.lookup.modelTemplateLabel(model)
                                }}</SelectValue>
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem value="__inherit__">{{
                                    t("settings.providerHub.inheritTemplate")
                                }}</SelectItem>
                                <SelectItem
                                    v-for="item in props.binding.activeTemplates"
                                    :key="templateKey(item)"
                                    :value="templateKey(item)"
                                >
                                    {{ templateOptionLabel(item) }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                    </div>
                    <div>
                        <h6 class="mb-1 text-xs font-semibold text-muted-foreground">
                            {{ t("settings.providerHub.params") }}
                        </h6>
                        <div class="grid grid-cols-1 gap-2 sm:grid-cols-3">
                            <label class="block">
                                <span class="text-muted-foreground">{{
                                    t("settings.providerHub.maxTokens")
                                }}</span>
                                <input
                                    :value="props.binding.paramDrafts[model]?.maxTokens"
                                    type="number"
                                    min="0"
                                    class="mt-0.5 w-full rounded border bg-background p-1.5"
                                    :disabled="props.state.readonly"
                                    :aria-label="
                                        t('settings.providerHub.maxTokensAria', {
                                            model,
                                        })
                                    "
                                    @input="
                                        emit(
                                            'update-param',
                                            model,
                                            'maxTokens',
                                            ($event.target as HTMLInputElement).value,
                                        )
                                    "
                                />
                            </label>
                            <label class="block">
                                <span class="text-muted-foreground">{{
                                    t("settings.providerHub.temperature")
                                }}</span>
                                <input
                                    :value="props.binding.paramDrafts[model]?.temperature"
                                    type="number"
                                    step="0.1"
                                    class="mt-0.5 w-full rounded border bg-background p-1.5"
                                    :disabled="props.state.readonly"
                                    :aria-label="
                                        t('settings.providerHub.temperatureAria', {
                                            model,
                                        })
                                    "
                                    @input="
                                        emit(
                                            'update-param',
                                            model,
                                            'temperature',
                                            ($event.target as HTMLInputElement).value,
                                        )
                                    "
                                />
                            </label>
                            <label class="block">
                                <span class="text-muted-foreground">{{
                                    t("settings.providerHub.timeout")
                                }}</span>
                                <input
                                    :value="props.binding.paramDrafts[model]?.timeout"
                                    type="number"
                                    min="0"
                                    class="mt-0.5 w-full rounded border bg-background p-1.5"
                                    :disabled="props.state.readonly"
                                    :aria-label="
                                        t('settings.providerHub.timeoutAria', {
                                            model,
                                        })
                                    "
                                    @input="
                                        emit(
                                            'update-param',
                                            model,
                                            'timeout',
                                            ($event.target as HTMLInputElement).value,
                                        )
                                    "
                                />
                            </label>
                        </div>
                        <div class="mt-2 flex items-center gap-2">
                            <button
                                class="rounded-md border px-2.5 py-1.5 text-xs transition-colors hover:border-primary disabled:opacity-50"
                                :disabled="props.state.readonly || props.state.savingParams"
                                :data-testid="`provider-model-params-save-${model}`"
                                @click="emit('save-params', model)"
                            >
                                {{
                                    props.state.savingParams
                                        ? t("settings.providerHub.savingParams")
                                        : t("settings.providerHub.saveParams")
                                }}
                            </button>
                            <span class="text-xs text-muted-foreground">
                                {{ t("settings.providerHub.paramsHint") }}
                            </span>
                        </div>
                    </div>
                </div>
            </li>
        </ul>
        <p v-else-if="!props.lookup.orphanModels.length" class="mt-2 text-sm text-muted-foreground">
            {{ t("settings.providerHub.noModels") }}
        </p>
        <section
            v-if="props.lookup.orphanModels.length"
            data-testid="provider-orphan-bindings"
            class="mt-3"
        >
            <h6 class="text-xs font-semibold text-amber-600">
                {{
                    props.lookup.modelsError
                        ? t("settings.providerHub.orphanTitleError")
                        : t("settings.providerHub.orphanTitle")
                }}
            </h6>
            <ul class="mt-1 divide-y">
                <li
                    v-for="model in props.lookup.orphanModels"
                    :key="`orphan-${model}`"
                    :data-testid="`provider-orphan-model-${model}`"
                    class="flex flex-wrap justify-between gap-2 py-2 text-xs"
                >
                    <span class="break-all">{{ model }}</span>
                    <Select
                        v-if="props.catalog.activeConnection.operation === 'chat'"
                        :model-value="props.lookup.currentModelKey(model) || '__inherit__'"
                        :disabled="props.state.readonly || props.state.bindingBusy"
                        @update:model-value="
                            emit(
                                'save-binding',
                                model,
                                String($event ?? '') === '__inherit__' ? '' : String($event ?? ''),
                            )
                        "
                    >
                        <SelectTrigger
                            class="max-w-full"
                            :aria-label="
                                t('settings.providerHub.modelTemplateAria', {
                                    model,
                                })
                            "
                        >
                            <SelectValue>{{ props.lookup.modelTemplateLabel(model) }}</SelectValue>
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem value="__inherit__">{{
                                t("settings.providerHub.inheritTemplate")
                            }}</SelectItem>
                            <SelectItem
                                v-for="item in props.binding.activeTemplates"
                                :key="templateKey(item)"
                                :value="templateKey(item)"
                            >
                                {{ templateOptionLabel(item) }}
                            </SelectItem>
                        </SelectContent>
                    </Select>
                    <span class="break-all text-amber-600">
                        {{ props.lookup.orphanNotice }}
                    </span>
                </li>
            </ul>
        </section>
    </section>
</template>
