<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import type { ProviderConnection } from "../../types/providerConnection";
import { probeTemplate, type TemplateProbeResult } from "../../services/apiRequestTemplates";
import { logger } from "../../lib/logger";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../ui/select";
import SettingsSectionCard from "./SettingsSectionCard.vue";

/**
 * task-1328 · 试发工具条从 `ContextTemplatesPanel.vue` 抽出的内聚块。
 *
 * <p>只搬位置，不改行为：连接筛选、模型联动、复位时机、四项回显与频控文案
 * 都与抽取前逐字相同。边界是 props/emit —— 父组件只提供「可选连接集合 + 当前模板的
 * apiType/bodySource 是否可发」，试发的自身状态（选中连接、模型、进行中、结果、错误）
 * 全部留在这里，不再散在面板脚本里。</p>
 */
const props = defineProps<{
    /** 当前选中的模板 id / 版本；换模板即复位试发面（抽取前父组件 watch 的三元组）。 */
    templateId: string | null;
    templateVersion: number | null;
    /** 当前模板的 apiType 三元组；连接按它过滤。空串/null ⇒ 没有匹配连接。 */
    apiTypeId: string;
    apiTypeVersion: number;
    /** 当前模板请求体；为空时试发按钮禁用（与抽取前 `!selected?.bodySource` 同义）。 */
    bodySource: string;
    /** 已加载的连接全集；本组件负责按 apiType 过滤，父组件不做二次筛选。 */
    connections: ProviderConnection[];
}>();
const { t } = useI18n();

const probeConnectionId = ref("");
const probeModel = ref("");
const probing = ref(false);
const probeResult = ref<TemplateProbeResult | null>(null);
const probeError = ref("");

const probeConnections = computed(() =>
    props.connections.filter(
        (item) =>
            item.enabled &&
            item.apiTypeId === props.apiTypeId &&
            item.apiTypeVersion === props.apiTypeVersion,
    ),
);
const probeConnection = computed(
    () => probeConnections.value.find((item) => item.id === probeConnectionId.value) ?? null,
);
const probeModels = computed(() => probeConnection.value?.manualModels ?? []);
const probeFacts = computed(() => {
    const result = probeResult.value;
    if (!result) return [];
    const rows = [
        {
            label: t("resources.modelTemplates.probeOutcome"),
            value:
                result.outcome === "ok"
                    ? t("resources.modelTemplates.probeOk")
                    : t("resources.modelTemplates.probeFailed"),
        },
        {
            label: t("resources.modelTemplates.probeStatus"),
            value: String(result.httpStatus ?? "—"),
        },
        { label: t("resources.modelTemplates.probeElapsed"), value: `${result.elapsedMs} ms` },
    ];
    if (result.errorCode)
        rows.push({
            label: t("resources.modelTemplates.probeErrorCode"),
            value: result.errorCode,
        });
    if (result.transportError)
        rows.push({
            label: t("resources.modelTemplates.probeTransport"),
            value: result.transportError,
        });
    return rows;
});
function resetProbe() {
    probeResult.value = null;
    probeError.value = "";
    if (
        !probeConnectionId.value ||
        !probeConnections.value.some((item) => item.id === probeConnectionId.value)
    ) {
        probeConnectionId.value = probeConnections.value[0]?.id ?? "";
    }
    const models = probeConnection.value?.manualModels ?? [];
    if (!models.includes(probeModel.value)) probeModel.value = models[0] ?? "";
}
watch(probeConnectionId, () => {
    const models = probeConnection.value?.manualModels ?? [];
    if (!models.includes(probeModel.value)) probeModel.value = models[0] ?? "";
});
/**
 * 与抽取前逐条对齐的两处复位：
 * ① 换模板（`selected.id/version/apiTypeId` 变）⇒ `resetProbe()`；
 * ② 连接集合晚到（父组件 `onMounted` 异步取回后调 `resetProbe()`）⇒ 也必须复位一次，
 *    否则首次进入时 `probeConnectionId` 为空，试发按钮点了只会报「先选连接与模型」。
 *    抽取前这两处都是同一个 `resetProbe()`，这里保持同一份实现、只把触发源拆成两个 watch。
 */
watch(
    () => [props.templateId, props.templateVersion, props.apiTypeId] as const,
    () => resetProbe(),
    { immediate: true },
);
watch(probeConnections, () => resetProbe(), { immediate: true });
function probeFailureText(cause: unknown): string {
    const code = (cause as { code?: string } | null)?.code ?? "";
    const fallback = t("resources.modelTemplates.probeFailed");
    if (code === "TEMPLATE_PROBE_RATE_LIMITED") {
        return t("resources.modelTemplates.probeRateLimited");
    }
    const detail = (cause as { detail?: string } | null)?.detail;
    return detail ? `${code || fallback}: ${detail}` : code || fallback;
}
async function runProbe() {
    if (probing.value) return;
    if (!probeConnectionId.value || !probeModel.value) {
        probeError.value = t("resources.modelTemplates.probeNeedsConnection");
        return;
    }
    probing.value = true;
    probeError.value = "";
    probeResult.value = null;
    try {
        probeResult.value = await probeTemplate({
            apiTypeId: props.apiTypeId,
            apiTypeVersion: props.apiTypeVersion,
            bodySource: props.bodySource,
            connectionId: probeConnectionId.value,
            model: probeModel.value,
        });
    } catch (cause) {
        logger.warn("API request template probe failed", cause);
        probeError.value = probeFailureText(cause);
    } finally {
        probing.value = false;
    }
}
</script>

<template>
    <SettingsSectionCard
        data-testid="api-request-probe"
        variant="nested"
        :title="t('resources.modelTemplates.probeTitle')"
        :heading-level="4"
        body-class="space-y-2"
    >
        <p
            v-if="probeConnections.length === 0"
            data-testid="api-request-probe-no-connection"
            class="text-xs text-muted-foreground"
        >
            {{ t("resources.modelTemplates.probeNoConnections") }}
        </p>
        <template v-else>
            <div class="flex flex-wrap items-center gap-2 text-xs">
                <Select
                    :model-value="probeConnectionId"
                    @update:model-value="(value) => (probeConnectionId = String(value ?? ''))"
                >
                    <SelectTrigger
                        :aria-label="t('resources.modelTemplates.probeConnection')"
                        data-testid="api-request-probe-connection"
                        class="min-w-0 max-w-[14rem] rounded border bg-background px-2 py-1"
                    >
                        <SelectValue>{{ probeConnection?.label ?? "" }}</SelectValue>
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem
                            v-for="item in probeConnections"
                            :key="item.id"
                            :value="item.id"
                        >
                            {{ item.label }}
                        </SelectItem>
                    </SelectContent>
                </Select>
                <input
                    v-model="probeModel"
                    :aria-label="t('resources.modelTemplates.probeModel')"
                    data-testid="api-request-probe-model"
                    list="api-request-probe-models"
                    :placeholder="t('resources.modelTemplates.probeModel')"
                    class="w-48 rounded border bg-background px-2 py-1"
                />
                <datalist id="api-request-probe-models">
                    <option v-for="name in probeModels" :key="name" :value="name" />
                </datalist>
                <button
                    type="button"
                    data-testid="api-request-probe-run"
                    :title="t('resources.modelTemplates.probeHint')"
                    class="rounded-md border px-3 py-1 text-xs disabled:opacity-60"
                    :disabled="probing || !bodySource"
                    @click="runProbe"
                >
                    {{
                        probing
                            ? t("resources.modelTemplates.probeRunning")
                            : t("resources.modelTemplates.probeRun")
                    }}
                </button>
            </div>
            <p
                v-if="probeError"
                role="alert"
                data-testid="api-request-probe-error"
                class="text-xs text-destructive"
            >
                {{ probeError }}
            </p>
            <div
                v-if="probeResult"
                data-testid="api-request-probe-result"
                class="space-y-1 text-xs"
            >
                <p v-for="row in probeFacts" :key="row.label">
                    <span class="text-muted-foreground">{{ row.label }}</span>
                    {{ row.value }}
                </p>
                <p class="text-muted-foreground">
                    {{ t("resources.modelTemplates.probeFirst200") }}
                </p>
                <pre
                    data-testid="api-request-probe-body"
                    class="max-h-40 overflow-auto whitespace-pre-wrap break-all rounded bg-muted p-2"
                    >{{ probeResult.first200 || "—" }}</pre>
            </div>
        </template>
    </SettingsSectionCard>
</template>
