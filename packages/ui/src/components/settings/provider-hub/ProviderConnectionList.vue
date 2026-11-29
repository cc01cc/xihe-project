<script setup lang="ts">
import { ref } from "vue";
import { useI18n } from "vue-i18n";
import { AlertTriangle } from "@lucide/vue";
import ProviderConnectionDetail from "../ProviderConnectionDetail.vue";
import ProviderConnectionDiscriminator from "../ProviderConnectionDiscriminator.vue";
import ProviderModelSection from "./ProviderModelSection.vue";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../../ui/select";
import type {
    ApiInputType,
    ProviderConnection,
    ProviderDefinition,
} from "../../../types/providerConnection";
import type { TemplateOption } from "../../../services/apiRequestTemplates";
import { templateKey, type TemplateRef } from "../../../services/apiRequestTemplates";
import { templateOptionLabel } from "./providerHubDisplay";
import type {
    ProviderModelBindingSource,
    ProviderModelCatalog,
    ProviderModelLookup,
    ProviderModelSectionState,
} from "./ProviderModelSection.vue";

export interface ProviderConnectionListState {
    connections: ProviderConnection[];
    connectionGroups: Array<{ providerId: string; items: ProviderConnection[] }>;
    defaultConnection: ProviderConnection | null;
    driftedProfile: { connectionKey: string } | null;
    activeConnection: ProviderConnection | undefined;
    activeProvider: ProviderDefinition | null;
    activeHasChatModels: boolean;
    activeModelCount: number;
    activeModels: string[];
    activeModelDetails: ProviderModelLookup["activeModelDetails"];
}

export interface ProviderConnectionDetailState {
    apiInputTypes: ApiInputType[];
    workspaceId?: string;
    readonly: boolean;
    savingConnection: boolean;
    verifyingId: string | null;
    savingDefault: boolean;
    loading: boolean;
    pullingModels: boolean;
    modelsErrorMessage: string;
    modelsLoadedOnce: boolean;
    modelsError: boolean;
}

export interface ProviderConnectionCallbacks {
    providerName: (providerId: string) => string;
    scopeLabel: (scope: ProviderConnection["scope"]) => string;
    statusLabel: (status: ProviderConnection["status"]) => string;
    statusClass: (status: ProviderConnection["status"]) => string;
    connectionNeedsKey: (connection: ProviderConnection) => boolean;
    selectConnection: (id: string) => void;
}

interface Props {
    state: ProviderConnectionListState;
    callbacks: ProviderConnectionCallbacks;
    detail: ProviderConnectionDetailState;
    modelState: ProviderModelSectionState;
    modelLookup: ProviderModelLookup;
    modelCatalog: ProviderModelCatalog;
    modelBinding: ProviderModelBindingSource;
    defaultTemplateLabel: string;
    activeTemplates: TemplateOption[];
    currentDefaultKey: () => string;
    connectionDefaults: Record<string, TemplateRef>;
}

const props = defineProps<Props>();

const emit = defineEmits<{
    "select-connection": [id: string];
    "save-connection": [input: import("../../../types/providerConnection").ProviderConnectionInput];
    "save-detail-key": [apiKey: string];
    "pull-models": [];
    verify: [];
    "set-default": [];
    delete: [];
    "save-default-binding": [value: string];
    "toggle-model": [model: string];
    "set-model-default": [model: string];
    "save-model-params": [model: string];
    "save-model-binding": [model: string, value: string];
    "update-param": [
        model: string,
        field: "maxTokens" | "temperature" | "timeout",
        value: string | number,
    ];
}>();

const { t } = useI18n();
const detailRef = ref<InstanceType<typeof ProviderConnectionDetail> | null>(null);
const defaultConnection = props.state.defaultConnection ?? ({ id: "" } as ProviderConnection);
defineExpose({ focusCredential: () => detailRef.value?.focusCredential() });

function modelBindingValue(value: unknown): string {
    return String(value ?? "") === "__builtin__" ? "" : String(value ?? "");
}
</script>

<template>
    <section
        data-testid="provider-master-detail"
        class="grid min-w-0 gap-4 lg:grid-cols-[minmax(240px,0.31fr)_minmax(0,0.69fr)]"
    >
        <nav :aria-label="t('settings.providerHub.navLabel')" class="min-w-0">
            <div class="mb-2.5 flex items-center justify-between">
                <h4 class="text-sm font-semibold">
                    {{ t("settings.providerHub.connected") }}
                </h4>
                <span class="text-xs text-muted-foreground">{{
                    t("settings.providerHub.connectionCount", {
                        count: props.state.connections.length,
                    })
                }}</span>
            </div>
            <div
                v-if="props.state.connections.length === 0"
                class="rounded-lg border border-dashed px-4 py-7 text-center text-sm text-muted-foreground"
            >
                {{ t("settings.providerHub.empty") }}
            </div>
            <!-- task-94：零连接时不能整枝跳过（原来这里是 v-else，空态命中即短路），
                 否则 profile 指向的失效连接条目会被藏起来；只要存在漂移就渲染这一块，
                 连接列表与筛选提示各自再有条件渲染。 -->
            <div
                v-if="props.state.connections.length > 0 || props.state.driftedProfile"
                class="space-y-4"
            >
                <!-- PLAN-0523 T3.2 漂移：存储的默认连接已不可见 → 顶部保留琥珀色失效条目 -->
                <article
                    v-if="props.state.driftedProfile"
                    data-testid="provider-default-drift"
                    class="min-w-0 rounded-lg border border-amber-300 bg-amber-50 p-3"
                >
                    <div class="flex flex-wrap items-center gap-2">
                        <span class="break-all font-mono text-sm font-semibold">{{
                            props.state.driftedProfile.connectionKey
                        }}</span>
                        <span
                            class="rounded bg-amber-200 px-1.5 py-0.5 text-xs font-semibold text-amber-900"
                            >{{ t("settings.providerHub.badgeDefault") }}</span
                        >
                        <span
                            class="inline-flex items-center gap-1.5 text-xs font-semibold text-amber-700"
                        >
                            <span class="size-1.5 rounded-full bg-current" />{{
                                t("settings.providerHub.driftBadge")
                            }}
                        </span>
                    </div>
                    <p class="mt-1 text-xs text-amber-700">
                        {{ t("settings.providerHub.driftDesc") }}
                    </p>
                </article>
                <p
                    v-if="
                        props.state.connections.length > 0 &&
                        props.state.connectionGroups.length === 0 &&
                        !props.state.defaultConnection
                    "
                    class="text-sm text-muted-foreground"
                >
                    {{ t("settings.providerHub.noMatch") }}
                </p>
                <!-- PLAN-0523 T3.2 默认连接置顶（徽标） -->
                <article
                    v-if="props.state.defaultConnection"
                    data-testid="provider-default-connection"
                    class="min-w-0 rounded-lg border bg-background p-3"
                    :class="{
                        'border-primary':
                            props.state.activeConnection?.id === props.state.defaultConnection.id,
                    }"
                    :data-connection-key="props.state.defaultConnection.connectionKey"
                >
                    <button
                        type="button"
                        class="block w-full min-w-0 rounded text-left outline-none focus-visible:ring-2 focus-visible:ring-primary/30"
                        :aria-pressed="
                            props.state.activeConnection?.id === props.state.defaultConnection.id
                        "
                        @click="emit('select-connection', props.state.defaultConnection.id)"
                    >
                        <div class="flex flex-wrap items-center gap-2">
                            <span class="break-all font-mono text-sm font-semibold">{{
                                props.state.defaultConnection.connectionKey
                            }}</span>
                            <span
                                class="rounded bg-primary/10 px-1.5 py-0.5 text-xs font-semibold text-primary"
                                >{{ t("settings.providerHub.badgeDefault") }}</span
                            >
                            <span class="text-xs text-muted-foreground">{{
                                props.callbacks.scopeLabel(props.state.defaultConnection.scope)
                            }}</span>
                            <span
                                class="inline-flex items-center gap-1.5 text-xs font-semibold"
                                :class="
                                    props.callbacks.statusClass(
                                        props.state.defaultConnection.status,
                                    )
                                "
                            >
                                <span class="size-1.5 rounded-full bg-current" />{{
                                    props.callbacks.statusLabel(
                                        props.state.defaultConnection.status,
                                    )
                                }}
                            </span>
                            <span
                                v-if="
                                    props.callbacks.connectionNeedsKey(
                                        props.state.defaultConnection,
                                    )
                                "
                                :data-testid="`provider-connection-needs-key-${defaultConnection.id}`"
                                class="inline-flex items-center gap-1 rounded bg-amber-100 px-1.5 py-0.5 text-xs font-semibold text-amber-700"
                            >
                                <AlertTriangle class="size-3" aria-hidden="true" />
                                {{ t("settings.providerHub.needsKeyBadge") }}
                            </span>
                        </div>
                        <div
                            class="mt-1 flex flex-wrap gap-x-3 gap-y-0.5 text-xs text-muted-foreground"
                        >
                            <span class="break-all">{{ props.state.defaultConnection.label }}</span>
                        </div>
                    </button>
                </article>
                <section
                    v-for="group in props.state.connectionGroups"
                    :key="group.providerId"
                    class="space-y-2"
                >
                    <h5 class="text-xs font-semibold text-muted-foreground">
                        {{ props.callbacks.providerName(group.providerId) }}
                    </h5>
                    <article
                        v-for="connection in group.items"
                        :key="connection.id"
                        class="min-w-0 rounded-lg border bg-background p-3"
                        :class="{
                            'border-primary': props.state.activeConnection?.id === connection.id,
                        }"
                        :data-testid="`provider-connection-${connection.providerId}`"
                        :data-connection-key="connection.connectionKey"
                    >
                        <button
                            type="button"
                            class="block w-full min-w-0 rounded text-left outline-none focus-visible:ring-2 focus-visible:ring-primary/30"
                            :aria-pressed="props.state.activeConnection?.id === connection.id"
                            @click="emit('select-connection', connection.id)"
                        >
                            <div class="flex flex-wrap items-center gap-2">
                                <span class="break-all font-mono text-sm font-semibold">{{
                                    connection.connectionKey
                                }}</span>
                                <span class="text-xs text-muted-foreground">{{
                                    props.callbacks.scopeLabel(connection.scope)
                                }}</span>
                                <span
                                    class="inline-flex items-center gap-1.5 text-xs font-semibold"
                                    :class="props.callbacks.statusClass(connection.status)"
                                >
                                    <span class="size-1.5 rounded-full bg-current" />{{
                                        props.callbacks.statusLabel(connection.status)
                                    }}
                                </span>
                                <span
                                    v-if="props.callbacks.connectionNeedsKey(connection)"
                                    :data-testid="`provider-connection-needs-key-${connection.id}`"
                                    class="inline-flex items-center gap-1 rounded bg-amber-100 px-1.5 py-0.5 text-xs font-semibold text-amber-700"
                                >
                                    <AlertTriangle class="size-3" aria-hidden="true" />
                                    {{ t("settings.providerHub.needsKeyBadge") }}
                                </span>
                            </div>
                            <div
                                class="mt-1 flex flex-wrap gap-x-3 gap-y-0.5 text-xs text-muted-foreground"
                            >
                                <span class="break-all">{{ connection.label }}</span>
                                <ProviderConnectionDiscriminator
                                    :connection="connection"
                                    :connections="props.state.connections"
                                />
                            </div>
                        </button>
                    </article>
                </section>
            </div>
        </nav>
        <section
            v-if="props.state.activeConnection"
            data-testid="provider-connection-detail"
            :data-connection-key="props.state.activeConnection.connectionKey"
            :data-connection-id="props.state.activeConnection.id"
            class="min-w-0 space-y-5 rounded-lg border bg-background p-4"
        >
            <ProviderConnectionDetail
                ref="detailRef"
                :connection="props.state.activeConnection"
                :provider="props.state.activeProvider"
                :needs-key="props.callbacks.connectionNeedsKey(props.state.activeConnection)"
                :api-input-types="props.detail.apiInputTypes"
                :workspace-id="props.detail.workspaceId"
                :readonly="props.detail.readonly"
                :saving="props.detail.savingConnection"
                :verifying="props.detail.verifyingId === props.state.activeConnection.id"
                :saving-default="props.detail.savingDefault"
                :can-set-default="props.state.activeHasChatModels"
                :models-loading="props.detail.loading || props.detail.pullingModels"
                :models-error="props.detail.modelsErrorMessage"
                :models-count="props.state.activeModelCount"
                :models-fetched="props.detail.modelsLoadedOnce && !props.detail.modelsError"
                @save="(input) => emit('save-connection', input)"
                @save-key="(key) => emit('save-detail-key', key)"
                @pull-models="emit('pull-models')"
                @verify="emit('verify')"
                @set-default="emit('set-default')"
                @delete="emit('delete')"
            />
            <section v-if="props.state.activeConnection.operation === 'chat'" class="border-t pt-4">
                <label class="block text-xs"
                    >{{ t("settings.providerHub.connDefaultTemplate") }}
                    <Select
                        :model-value="props.currentDefaultKey() || '__builtin__'"
                        :disabled="props.detail.readonly || props.modelState.bindingBusy"
                        @update:model-value="
                            emit('save-default-binding', modelBindingValue($event))
                        "
                    >
                        <SelectTrigger
                            class="mt-1 w-full"
                            :aria-label="t('settings.providerHub.connDefaultTemplate')"
                        >
                            <SelectValue>{{ props.defaultTemplateLabel }}</SelectValue>
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem value="__builtin__">{{
                                t("settings.providerHub.builtinTemplate")
                            }}</SelectItem>
                            <SelectItem
                                v-for="item in props.activeTemplates"
                                :key="templateKey(item)"
                                :value="templateKey(item)"
                            >
                                {{ templateOptionLabel(item) }}
                            </SelectItem>
                        </SelectContent>
                    </Select>
                </label>
            </section>
            <ProviderModelSection
                :state="props.modelState"
                :lookup="props.modelLookup"
                :catalog="props.modelCatalog"
                :binding="props.modelBinding"
                @toggle="(model) => emit('toggle-model', model)"
                @set-default="(model) => emit('set-model-default', model)"
                @save-params="(model) => emit('save-model-params', model)"
                @save-binding="(model, value) => emit('save-model-binding', model, value)"
                @update-param="(model, field, value) => emit('update-param', model, field, value)"
            />
        </section>
        <p v-else class="py-7 text-sm text-muted-foreground">
            {{ t("settings.providerHub.selectConnection") }}
        </p>
    </section>
</template>
