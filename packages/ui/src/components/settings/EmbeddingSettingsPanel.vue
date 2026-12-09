<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { ApiError } from "../../composables/api";
import { humanizeErrorCode } from "../../lib/errorMessages";
import {
    embeddingConnections,
    fetchEmbeddingEffective,
    isEmbeddingWriteLayer,
    saveEmbeddingProfile,
    testEmbedding,
    type EmbeddingEffectiveProfile,
    type EmbeddingTestResult,
    type EmbeddingWriteLayer,
} from "../../services/embeddingProfile";
import { useConfigStore, type ConfigLayer } from "../../stores/config";
import type { ProviderConnection } from "../../types/providerConnection";
import { logger } from "../../lib/logger";
import SettingsSectionCard from "./SettingsSectionCard.vue";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";

const props = defineProps<{
    // task-253：工作区层已从 UI 移除。PLAN-0764 T1.5：实例层也渲染本面板（写 profile 单元），
    // 连接仍按消费用户 scope 解析（CP strictResolveConnection），实例层只负责默认身份。
    //
    // D-1122 / T2.4：embedding 退出工作区层 ⇒ 本面板**只在 instance / user 两层挂载**
    // （分派守卫在 ConfigLayerPanels.vue）。prop 类型仍是 ConfigLayer（它由矩阵派生、
    // 不在这里收窄），真正的收窄在 saveEmbeddingProfile 的签名 + 下面的 persistLayer
    // 双保险：签名挡住"写了不该写的层"，persistLayer 挡住"渲染了不该渲染的层"。
    layer: ConfigLayer;
    saving?: boolean;
    readonly?: boolean;
}>();

const emit = defineEmits<{
    (e: "saved"): void;
    /**
     * task-26：接进设置页离开守卫的**同一套**域级 dirty 通道（父组件聚合表），不是第二套信号。
     * 判据只有一处：本面板的选中连接 vs **已保存 profile 反解出来的连接**
     * （`currentProfileConnectionId`，:77-86 用 providerId+connectionKey 反查，不另存基准）。
     */
    (e: "dirty", dirty: boolean): void;
}>();

const { t } = useI18n(),
    configStore = useConfigStore();
/**
 * D-1122 / T2.4：只有 instance / user 能写 embedding profile（工作区层没有该写面）。
 * 为 null 时两个写入口直接返回 —— 「前端不画不该做的按钮」在**类型层**也成立。
 */
const persistLayer = computed<EmbeddingWriteLayer | null>(() =>
    isEmbeddingWriteLayer(props.layer) ? props.layer : null,
);
// Pre-load fallback only; the server-served contract wins once loaded.
const FALLBACK_MODEL = "tongyi-embedding-vision-flash-2026-03-06";
const FALLBACK_DIMENSION = 768;

/** PLAN-0523 T3.5: subscribe to the store's single-source connection list. */
const connections = computed<ProviderConnection[]>(() => configStore.providerConnections);
const effective = ref<EmbeddingEffectiveProfile | null>(null);
const selectedConnectionId = ref<string>("");
const testing = ref(false);
const testResult = ref<EmbeddingTestResult | null>(null);
const loading = ref(true);

const candidateConnections = computed(() => embeddingConnections(connections.value));

const contractModel = computed(() => effective.value?.contract?.modelId ?? FALLBACK_MODEL);
const contractDimension = computed(
    () => effective.value?.contract?.dimension ?? FALLBACK_DIMENSION,
);

const selectedConnection = computed(
    () => candidateConnections.value.find((item) => item.id === selectedConnectionId.value) ?? null,
);

const currentProfileConnectionId = computed(() => {
    if (!effective.value?.profile) return "";
    return (
        candidateConnections.value.find(
            (item) =>
                item.providerId === effective.value?.profile?.providerId &&
                item.connectionKey === effective.value?.profile?.connectionKey,
        )?.id ?? ""
    );
});

/** F-07：`pinned-contract` 是 CP 内部来源值，正文必须给能读的说法；未知值原样显示。 */
function modelSourceText(source: string | null | undefined): string {
    if (!source) return "";
    if (source === "pinned-contract") return t("settings.embeddingModelSourcePinned");
    return source;
}

/** F-07：`profileScope` 是 meta 机器值（instance/user/workspace-default），正文用「实例层/个人层」。 */
function profileScopeText(scope: string | null | undefined): string {
    const KEY: Record<string, string> = {
        instance: "settings.ia.layerInstanceShort",
        user: "settings.ia.layerUserShort",
        workspace: "settings.ia.layerWorkspaceShort",
        "workspace-default": "settings.ia.layerWorkspaceDefaultShort",
    };
    const key = scope ? KEY[scope] : undefined;
    return key ? t(key) : (scope ?? "");
}

const effectiveSourceScope = computed(
    () => effective.value?.profileScope ?? effective.value?.resolved?.profileScope ?? "",
);

const effectiveConnection = computed(() => {
    const resolved = effective.value?.resolved;
    const profile = effective.value?.profile;
    return (
        candidateConnections.value.find((item) => item.id === resolved?.providerConnectionId) ??
        candidateConnections.value.find(
            (item) =>
                profile !== null &&
                profile !== undefined &&
                item.providerId === profile.providerId &&
                item.connectionKey === profile.connectionKey,
        ) ??
        null
    );
});

const effectiveValueText = computed(() => {
    const connection = effectiveConnection.value;
    if (connection) return connection.label || connection.connectionKey;
    const profile = effective.value?.profile;
    if (profile) return `${profile.providerId} / ${profile.connectionKey}`;
    return t("settings.ia.embeddingEffectiveUnset");
});

const effectiveSourceText = computed(
    () =>
        profileScopeText(effectiveSourceScope.value) ||
        t("settings.ia.embeddingEffectiveSourceUnset"),
);

async function load() {
    loading.value = true;
    try {
        // task-253：全局设置没有工作区上下文，effective 按实例/用户层求值即可。
        const profile = await fetchEmbeddingEffective();
        await configStore.loadProviderConnections();
        effective.value = profile;
        selectedConnectionId.value = currentProfileConnectionId.value;
    } catch (cause) {
        logger.warn("Embedding settings load failed", cause);
    } finally {
        loading.value = false;
    }
}

/**
 * task-26：本域草稿是否有未保存编辑。
 *
 * <p>为什么比较的是「连接 id」而不是整个 profile 对象：本面板唯一可编辑项就是连接选择
 * （model/dimension 是 CP 的 pinned 契约，只读展示）。载入后 `load()` 会把
 * `selectedConnectionId` 设成 `currentProfileConnectionId`（:114），所以「没动」恒为 false ——
 * 不会出现一进页面就脏、离开就弹框的假拦截。</p>
 */
const draftDirty = computed(() => selectedConnectionId.value !== currentProfileConnectionId.value);
watch(draftDirty, (dirty) => emit("dirty", dirty), { immediate: true });
// 卸载归零，理由同 ConfigDomainPanel.vue:188-192。
onBeforeUnmount(() => emit("dirty", false));

async function handleSave() {
    const writeLayer = persistLayer.value;
    if (!writeLayer) return;
    if (!selectedConnection.value) {
        toast.error(t("settings.embeddingSelectRequired"));
        return;
    }
    try {
        await saveEmbeddingProfile(writeLayer, {
            providerId: selectedConnection.value.providerId,
            connectionKey: selectedConnection.value.connectionKey,
            model: contractModel.value,
        });
        toast.success(t("settings.embeddingSaved"));
        await load();
        emit("saved");
    } catch (cause) {
        logger.warn("Embedding profile save failed", cause);
        toast.error(t("settings.embeddingSaveFailed"));
    }
}

async function handleClear() {
    const writeLayer = persistLayer.value;
    if (!writeLayer) return;
    try {
        await saveEmbeddingProfile(writeLayer, null);
        toast.success(t("settings.embeddingCleared"));
        await load();
        emit("saved");
    } catch (cause) {
        logger.warn("Embedding profile clear failed", cause);
        toast.error(t("settings.embeddingSaveFailed"));
    }
}

async function handleTest() {
    testing.value = true;
    testResult.value = null;
    try {
        const result = await testEmbedding();
        testResult.value = result;
        if (result.status === "ok") {
            toast.success(t("settings.embeddingTestOk"));
        } else {
            // task-14 / F-07：CP 的 errorCode 不直出，走统一 error→中文文案（未知码保留在括号里供支持排查）。
            toast.error(humanizeErrorCode(result.errorCode));
        }
    } catch (cause) {
        logger.warn("Embedding test failed", cause);
        const code =
            cause instanceof ApiError
                ? cause.problem.code || "EMBEDDING_PROVIDER_UNREACHABLE"
                : "EMBEDDING_PROVIDER_UNREACHABLE";
        testResult.value = { status: "error", errorCode: code };
        toast.error(humanizeErrorCode(code));
    } finally {
        testing.value = false;
    }
}

onMounted(load);
</script>

<template>
    <SettingsSectionCard
        data-testid="embedding-settings"
        :title="t('settings.domainEmbedding')"
        :heading-level="3"
    >
        <p
            v-if="layer === 'instance'"
            class="pb-1 text-xs text-muted-foreground"
            data-testid="embedding-instance-note"
        >
            {{ t("settings.embeddingInstanceNote") }}
        </p>
        <div class="space-y-3">
            <div v-if="loading" class="text-sm text-muted-foreground">
                {{ t("common.loading") }}
            </div>
            <template v-else>
                <div class="space-y-1">
                    <label class="text-xs text-muted-foreground">
                        {{ t("settings.embeddingConnection") }}
                    </label>
                    <Select
                        :model-value="selectedConnectionId || '__none__'"
                        :disabled="readonly"
                        @update:model-value="
                            (value) =>
                                (selectedConnectionId =
                                    value === '__none__' ? '' : String(value ?? ''))
                        "
                    >
                        <SelectTrigger
                            data-testid="embedding-connection-select"
                            class="w-full border rounded px-2 py-1.5 text-sm bg-background disabled:opacity-60"
                        >
                            <SelectValue :placeholder="t('settings.embeddingConnectionNone')" />
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem value="__none__">{{
                                t("settings.embeddingConnectionNone")
                            }}</SelectItem>
                            <SelectItem
                                v-for="connection in candidateConnections"
                                :key="connection.id"
                                :value="connection.id"
                            >
                                {{ connection.label || connection.connectionKey }}
                                ({{
                                    connection.scope === "USER"
                                        ? t("settings.embeddingScopeUser")
                                        : t("settings.embeddingScopeWorkspace")
                                }})
                            </SelectItem>
                        </SelectContent>
                    </Select>
                    <p
                        v-if="candidateConnections.length === 0"
                        class="text-xs text-muted-foreground"
                    >
                        {{ t("settings.embeddingNoConnections") }}
                    </p>
                </div>

                <dl
                    class="grid grid-cols-2 gap-x-4 gap-y-1 text-sm"
                    data-testid="embedding-contract"
                >
                    <dt class="text-muted-foreground">{{ t("settings.embeddingModel") }}</dt>
                    <dd class="font-mono text-xs break-all">{{ contractModel }}</dd>
                    <dt class="text-muted-foreground">{{ t("settings.embeddingDimension") }}</dt>
                    <dd class="font-mono">{{ contractDimension }}</dd>
                    <dt class="text-muted-foreground">
                        {{ t("settings.ia.embeddingEffectiveValue") }}
                    </dt>
                    <dd data-testid="embedding-effective-value">{{ effectiveValueText }}</dd>
                    <dt class="text-muted-foreground">
                        {{ t("settings.ia.embeddingEffectiveSource") }}
                    </dt>
                    <dd data-testid="embedding-effective-source">{{ effectiveSourceText }}</dd>
                    <template v-if="effective?.resolved">
                        <dt class="text-muted-foreground">
                            {{ t("settings.embeddingModelSource") }}
                        </dt>
                        <dd>
                            {{
                                modelSourceText(effective.resolved?.modelSource) ||
                                effective.profile?.model
                            }}
                        </dd>
                    </template>
                </dl>

                <div class="flex flex-wrap gap-2">
                    <button
                        v-if="!readonly"
                        data-testid="embedding-save"
                        class="px-3 py-1.5 text-sm border rounded hover:bg-muted disabled:opacity-50"
                        :disabled="saving || !selectedConnection"
                        @click="handleSave"
                    >
                        {{ t("common.save") }}
                    </button>
                    <button
                        v-if="!readonly"
                        data-testid="embedding-clear"
                        class="px-3 py-1.5 text-sm border rounded hover:bg-muted"
                        :disabled="!effective?.profile"
                        @click="handleClear"
                    >
                        {{ t("settings.embeddingClearInherit") }}
                    </button>
                    <button
                        data-testid="embedding-test"
                        class="px-3 py-1.5 text-sm border rounded hover:bg-muted disabled:opacity-50"
                        :disabled="testing || !effective?.profile"
                        @click="handleTest"
                    >
                        {{ testing ? t("common.loading") : t("settings.embeddingTest") }}
                    </button>
                </div>

                <div
                    v-if="testResult"
                    class="text-xs space-y-0.5 border rounded p-2"
                    data-testid="embedding-test-result"
                >
                    <div>
                        {{ t("settings.embeddingTestStatus") }}:
                        {{
                            testResult.status === "ok"
                                ? t("settings.embeddingTestOk")
                                : t("settings.embeddingTestFailed")
                        }}
                    </div>
                    <div v-if="testResult.model">
                        {{ t("settings.embeddingModel") }}: {{ testResult.model }}
                    </div>
                    <div v-if="testResult.dimension">
                        {{ t("settings.embeddingDimension") }}: {{ testResult.dimension }}
                    </div>
                    <div v-if="testResult.requestId" class="font-mono break-all">
                        requestId: {{ testResult.requestId }}
                    </div>
                    <div v-if="testResult.errorCode" class="text-red-600">
                        {{ humanizeErrorCode(testResult.errorCode) }}
                    </div>
                </div>
            </template>
        </div>
    </SettingsSectionCard>
</template>
