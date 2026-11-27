<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import type { ConfigLayer } from "../../stores/config";
import {
    listApiInputTypes,
    listProviderConnections,
} from "../../services/providerConnectionService";
import {
    parseTemplates,
    probeTemplate,
    readTemplateConfig,
    validateTemplate,
    type ApiRequestTemplate,
    type TemplateDiagnostic,
    type TemplateProbeResult,
} from "../../services/apiRequestTemplates";
import JsonFieldEditor from "./JsonFieldEditor.vue";
import type { ApiInputType, ProviderConnection } from "../../types/providerConnection";
import { logger } from "../../lib/logger";
import { formatApiType } from "../../lib/apiTypeLabels";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../ui/select";

const props = defineProps<{
    entries: Record<string, string>;
    saving: boolean;
    layer: ConfigLayer;
    readonly?: boolean;
    /**
     * 保存写入口，由父组件注入：必须 await 到真实 PUT 200 才 resolve，失败要抛。
     * 未注入时退回 emit("save")（仅单元测试/旧调用方兼容，此时无法感知真实结果）。
     */
    submit?: (entries: Record<string, string>) => Promise<void>;
}>();
const emit = defineEmits<{
    save: [entries: Record<string, string>];
    /** task-26：接进设置页离开守卫的**同一套**域级 dirty 通道（父组件聚合表），不是第二套信号。 */
    dirty: [dirty: boolean];
}>();
const { t } = useI18n();
/**
 * api-request-templates 只有 instance/user 两层显式读（契约 readTemplateConfig 的 type），
 * 而它的面板只在这两层出现；这里把共享的 ConfigLayer 收窄成面板真正会用的两个值。
 */
const templateLayer = computed<"instance" | "user">(() =>
    props.layer === "instance" ? "instance" : "user",
);
const templates = ref<ApiRequestTemplate[]>([]);
const types = ref<ApiInputType[]>([]);
const builtins = ref<ApiRequestTemplate[]>([]);
const selected = ref<ApiRequestTemplate | null>(null);
/**
 * task-964：选中项是不是「内置投影」决定详情区是否只读。用显式标记而不是按 id 猜，
 * 因为用户层也可能存在与内置同 id 的历史行（那是用户可编辑的模板）。
 */
const selectedBuiltin = ref(false);
/** task-34：JSON 编辑区（CodeMirror 6）句柄 —— 变量插入要落在光标处。 */
const editorRef = ref<InstanceType<typeof JsonFieldEditor> | null>(null);
const selectedType = ref("");
const diagnostics = ref<TemplateDiagnostic[]>([]);
const validating = ref(false);
const submitting = ref(false);
const busy = computed(() => props.saving || submitting.value || validating.value);
const error = ref("");
/**
 * task-1206 试发：模板本身不持凭据，凭据属于连接 ⇒ 用户选一条同 apiType 的连接。
 * 结果面板固定回显四项（原始 HTTP status / 首 200 字节 / 耗时 / 错误码），
 * 因为供应商会把 404 包成 400，只按状态映射文案必然误判。
 */
const connections = ref<ProviderConnection[]>([]);
const probeConnectionId = ref("");
const probeModel = ref("");
const probing = ref(false);
const probeResult = ref<TemplateProbeResult | null>(null);
const probeError = ref("");
const probeConnections = computed(() =>
    connections.value.filter(
        (item) =>
            item.enabled &&
            item.apiTypeId === selected.value?.apiTypeId &&
            item.apiTypeVersion === selected.value?.apiTypeVersion,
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
            label: t("settings.apiRequest.probeOutcome"),
            value:
                result.outcome === "ok"
                    ? t("settings.apiRequest.probeOk")
                    : t("settings.apiRequest.probeFailed"),
        },
        { label: t("settings.apiRequest.probeStatus"), value: String(result.httpStatus ?? "—") },
        { label: t("settings.apiRequest.probeElapsed"), value: `${result.elapsedMs} ms` },
    ];
    if (result.errorCode)
        rows.push({ label: t("settings.apiRequest.probeErrorCode"), value: result.errorCode });
    if (result.transportError)
        rows.push({ label: t("settings.apiRequest.probeTransport"), value: result.transportError });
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
watch(
    () => [selected.value?.id, selected.value?.version, selected.value?.apiTypeId] as const,
    () => resetProbe(),
);
function probeFailureText(cause: unknown): string {
    const code = (cause as { code?: string } | null)?.code ?? "";
    const fallback = t("settings.apiRequest.probeFailed");
    if (code === "TEMPLATE_PROBE_RATE_LIMITED") return t("settings.apiRequest.probeRateLimited");
    const detail = (cause as { detail?: string } | null)?.detail;
    return detail ? `${code || fallback}: ${detail}` : code || fallback;
}
async function runProbe() {
    const current = selected.value;
    if (!current || probing.value) return;
    if (!probeConnectionId.value || !probeModel.value) {
        probeError.value = t("settings.apiRequest.probeNeedsConnection");
        return;
    }
    probing.value = true;
    probeError.value = "";
    probeResult.value = null;
    try {
        probeResult.value = await probeTemplate({
            apiTypeId: current.apiTypeId,
            apiTypeVersion: current.apiTypeVersion,
            bodySource: current.bodySource,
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
let generation = 0;
onBeforeUnmount(() => {
    generation++;
});
const builtinIds = computed(() => new Set(builtins.value.map((item) => item.id)));
/**
 * task-964：内置模板是实例层代码投影（task-944），读面可见但不可改。
 * 判据用 (layer, id)：用户层的同名 id 只可能是用户自己的模板，不按实例内置名单收紧。
 */
function isBuiltinRow(item: ApiRequestTemplate): boolean {
    return props.layer === "instance" && builtinIds.value.has(item.id);
}
/** 内置行显示名：按 API Type 的本地化短名重建，不直出 CP 的英文名或 wire 串。 */
function builtinBaseName(item: ApiRequestTemplate): string {
    return formatApiType(item.apiTypeId, null, t);
}
function builtinDisplayName(item: ApiRequestTemplate): string {
    return builtinBaseName(item) + t("settings.apiRequest.builtinSuffix");
}
function templateDisplayName(item: ApiRequestTemplate): string {
    if (!isBuiltinRow(item)) return item.name;
    return builtinDisplayName(item);
}
const palette = [
    "user_input",
    "agent_instructions",
    // PLAN-0632 Gate G-0: model-visible context blocks. Empty until PLAN-0628 (skills listing)
    // and PLAN-0629 (memory) produce content; seeding them here keeps authoring truthful.
    "skill_catalog",
    "agent_memory",
    "model",
    "conversation_history",
    "tools",
    "rag_context",
];
const latest = computed(() => {
    const result = new Map<string, ApiRequestTemplate>();
    for (const item of templates.value)
        if (!result.has(item.id) || result.get(item.id)!.version < item.version)
            result.set(item.id, item);
    return [...result.values()];
});
/**
 * task-964：用户层也要能看到实例内置（只读），并按行复制成**自己的**可编辑模板。
 * 实例层的内置已经由 CP 合并进 `entries`，所以只在非实例层补这一段，避免重复两行。
 */
const builtinRows = computed(() => {
    if (props.layer === "instance") return [];
    const byId = new Map<string, ApiRequestTemplate>();
    for (const item of builtins.value) {
        const current = byId.get(item.id);
        if (!current || current.version < item.version) byId.set(item.id, item);
    }
    return [...byId.values()].filter(
        (item) => !latest.value.some((candidate) => candidate.id === item.id),
    );
});
const revisions = computed(() =>
    templates.value
        .filter((item) => item.id === selected.value?.id)
        .sort((a, b) => b.version - a.version),
);
watch(
    () => [props.layer, props.entries.templates] as const,
    ([layer, raw], previous) => {
        if (!previous || layer !== previous[0]) {
            generation++;
            selected.value = null;
            selectedBuiltin.value = false;
            diagnostics.value = [];
            error.value = "";
            validating.value = false;
        }
        templates.value = parseTemplates(raw);
        // task-426：初始选中必须与左列**同源** —— 左列 v-for 用的是 `latest`（每 id 取 max
        // version），这里原先取 `templates[0]`（原始数组顺序）⇒ 存储里旧版本排在前面时首屏
        // 「列表 v2 / 详情 v1」（真栈恒定复现，证据 2026-11-14-instance-flow-audit/
        // template-race-samples.json）。只改**初始**选择：用户手动选旧 revision 的行为不变。
        if (!selected.value) {
            const first = latest.value[0];
            selected.value = first ? { ...first } : null;
        }
    },
    { immediate: true },
);
onMounted(async () => {
    const currentGeneration = generation;
    try {
        const [catalog, entries] = await Promise.all([
            listApiInputTypes(),
            readTemplateConfig("instance"),
        ]);
        if (currentGeneration !== generation) return;
        types.value = catalog.types.filter((item) => item.operation === "chat");
        builtins.value = parseTemplates(entries.templates).filter(
            (item) => item.status === "published",
        );
        if (selected.value) selectedBuiltin.value = isBuiltinRow(selected.value);
        selectedType.value = types.value[0] ? typeKey(types.value[0]) : "";
    } catch (cause) {
        if (currentGeneration !== generation) return;
        logger.warn("API request editor metadata load failed", cause);
        error.value = t("settings.apiRequest.loadFailed");
    }
    // 探针面是辅助功能：连接读失败只让「试发」不可用，不能把模板编辑器一起打成空态。
    try {
        const connectionList = await listProviderConnections();
        if (currentGeneration !== generation) return;
        connections.value = connectionList.connections;
    } catch (cause) {
        if (currentGeneration !== generation) return;
        logger.warn("Provider connection load failed for probe", cause);
    }
    resetProbe();
});
function typeKey(item: ApiInputType) {
    return item.apiTypeId + "@" + item.version;
}
function select(item: ApiRequestTemplate) {
    selected.value = { ...item };
    selectedBuiltin.value = isBuiltinRow(item);
    diagnostics.value = [];
    error.value = "";
}
function selectBuiltinRow(item: ApiRequestTemplate) {
    selected.value = { ...item };
    selectedBuiltin.value = true;
    diagnostics.value = [];
    error.value = "";
}
function create() {
    const type = types.value.find((item) => typeKey(item) === selectedType.value);
    const builtin = builtins.value.find(
        (item) => item.apiTypeId === type?.apiTypeId && item.apiTypeVersion === type.version,
    );
    if (!type || !builtin) {
        error.value = t("settings.apiRequest.defaultUnavailable");
        return;
    }
    selected.value = {
        id: crypto.randomUUID(),
        version: 1,
        name: t("settings.apiRequest.untitled"),
        description: "",
        apiTypeId: type.apiTypeId,
        apiTypeVersion: type.version,
        bodySource: builtin.bodySource,
        status: "draft",
    };
    selectedBuiltin.value = false;
    diagnostics.value = [];
}
/**
 * task-964 B2：内置行级「复制为我的模板」——复制 body 到一条**新 id 的草稿**，
 * 让用户在实例层（或用户层的新建路径）继续改名/保存；内置行本身仍只读。
 */
function copyBuiltin(item: ApiRequestTemplate) {
    selected.value = {
        id: crypto.randomUUID(),
        version: 1,
        name: t("settings.apiRequest.copyName", { name: builtinBaseName(item) }),
        description: t("settings.apiRequest.copyDescription"),
        apiTypeId: item.apiTypeId,
        apiTypeVersion: item.apiTypeVersion,
        bodySource: item.bodySource,
        status: "draft",
    };
    selectedBuiltin.value = false;
    diagnostics.value = [];
    error.value = "";
    toast.info(t("settings.apiRequest.copied"));
}
function insertVariable(name: string) {
    if (!selected.value) return;
    const token = "${xh." + name + "}";
    // task-34：插入点由编辑器决定（CM6 光标）；旧实现的 textarea selectionStart 已不存在。
    const editor = editorRef.value;
    if (editor) editor.insertText(token);
    else selected.value.bodySource += token;
}
/**
 * P2-2 ③：模板状态是 CP 枚举（`draft`/`published`），中文界面里不许直出裸英文。
 * 未登记的值**原样返回**（新增状态不会显示成空白或错误中文）。
 */
const STATUS_LABEL_KEYS: Record<string, string> = {
    draft: "settings.apiRequest.statusDraft",
    published: "settings.apiRequest.statusPublished",
};
function statusLabel(status: string | null | undefined): string {
    if (!status) return "—";
    const key = STATUS_LABEL_KEYS[status];
    return key ? t(key) : status;
}

/**
 * 只做排版：`JSON.parse` → `JSON.stringify(…, null, 2)`（两空格缩进）。
 * 语义不变：`${xh.*}` 等字符串值原样保留，不增删字段，不自动补默认值。
 * 非法 JSON 就地报错且**不改写原文**（不静默、不「尽力修复」）。
 */
function nextRevision(status: ApiRequestTemplate["status"]): ApiRequestTemplate | null {
    if (!selected.value) return null;
    const persisted = templates.value.find(
        (item) => item.id === selected.value!.id && item.version === selected.value!.version,
    );
    const max = Math.max(
        0,
        ...templates.value
            .filter((item) => item.id === selected.value!.id)
            .map((item) => item.version),
    );
    return {
        ...selected.value,
        status,
        version: persisted?.status === "published" ? max + 1 : selected.value.version,
    };
}
/**
 * 保存成功后回读服务端列表：列表原本只来自 props，父层未及时回填时用户会看到
 * 「保存成功但模板不出现」，因此这里以服务端返回为准再对齐一次。
 */
async function refreshTemplatesFromServer() {
    try {
        const entries = await readTemplateConfig(templateLayer.value);
        templates.value = parseTemplates(entries.templates);
        if (props.layer === "instance") {
            builtins.value = templates.value.filter((item) => item.status === "published");
        }
        if (selected.value) selectedBuiltin.value = isBuiltinRow(selected.value);
    } catch (cause) {
        logger.warn("API request template refresh after save failed", cause);
    }
    const persisted = templates.value.find(
        (item) => item.id === selected.value?.id && item.version === selected.value?.version,
    );
    if (persisted) selected.value = { ...persisted };
}

/**
 * 正文的**格式无关**形态：能解析就按 JSON 值比较，解析不了才退回原文比较。
 *
 * <p>为什么不直接比字符串：`JsonFieldEditor` 首次拿到值会**格式化**（缩进态）并 emit
 * 回 v-model（`JsonFieldEditor.vue:89-99 seedOnce`）⇒ 一进面板 `bodySource` 就从
 * 压缩态变成缩进态。按原文比较会把这次纯排版改动判成「未保存编辑」，
 * 表现是刚打开模板页、什么都没动，离开就弹确认框。</p>
 */
function canonicalBody(text: string | undefined): string {
    if (!text) return "";
    try {
        return JSON.stringify(JSON.parse(text));
    } catch {
        return text;
    }
}
/** 参与"是否改过"比较的字段（`version` 单独比，因为它决定是「改这一版」还是「出新一版」）。 */
function templateSignature(item: ApiRequestTemplate | null): string {
    if (!item) return "";
    return JSON.stringify([
        item.id,
        item.version,
        item.name,
        item.description,
        item.apiTypeId,
        item.apiTypeVersion,
        canonicalBody(item.bodySource),
        item.status,
    ]);
}
/**
 * task-26：本域草稿是否有未保存编辑。
 *
 * <p>判据 = 当前编辑副本 vs **同一 id+version 的已存版本**；`create()` 产出的新模板在已存列表里
 * 找不到同 id 同 version ⇒ 判为脏（它确实还没落库）。`select()`(`:124`) 只是复制一份已存模板，
 * 不改字段 ⇒ 选中本身不算改动，不会一进页面就弹离开确认。</p>
 */
const draftDirty = computed(() => {
    const current = selected.value;
    if (!current) return false;
    const persisted = templates.value.find(
        (item) => item.id === current.id && item.version === current.version,
    );
    if (!persisted) return true;
    return templateSignature(persisted) !== templateSignature(current);
});
watch(draftDirty, (dirty) => emit("dirty", dirty), { immediate: true });
// 卸载归零，理由同 ConfigDomainPanel.vue:188-192。
onBeforeUnmount(() => emit("dirty", false));

async function save(publish: boolean) {
    // 按钮在 busy 时已禁用；这里只兜并发重复点击，不再「静默无反应」。
    if (busy.value) return;
    const currentGeneration = generation;
    const next = nextRevision(publish ? "published" : "draft");
    if (!next) {
        error.value = t("settings.apiRequest.fallbackEmpty");
        return;
    }
    error.value = "";
    if (!next.name.trim()) {
        error.value = t("settings.apiRequest.nameRequired");
        return;
    }
    if (publish) {
        validating.value = true;
        const identity = selected.value;
        try {
            const result = await validateTemplate(next);
            if (currentGeneration !== generation || selected.value !== identity) return;
            diagnostics.value = result.diagnostics;
            if (!result.valid) return;
        } catch (cause) {
            if (currentGeneration !== generation) return;
            logger.warn("API request validation failed", cause);
            error.value = t("settings.apiRequest.validationFailed");
            return;
        } finally {
            if (currentGeneration === generation) validating.value = false;
        }
    }
    if (currentGeneration !== generation) return;
    const updated = templates.value.filter(
        (item) => item.id !== next.id || item.version !== next.version,
    );
    updated.push(next);
    const entries = { ...props.entries, templates: JSON.stringify(updated) };
    submitting.value = true;
    try {
        if (props.submit) {
            // 只有在真实 PUT 200 后才会走到这里。
            await props.submit(entries);
        } else {
            emit("save", entries);
        }
        selected.value = next;
        await refreshTemplatesFromServer();
        toast.success(t("common.saved"));
    } catch (cause) {
        const message =
            cause instanceof Error && cause.message ? cause.message : t("settings.saveFailed");
        logger.warn("API request template save failed", cause);
        error.value = message;
        toast.error(message);
    } finally {
        submitting.value = false;
    }
}
</script>

<template>
    <section
        class="mb-2 overflow-hidden rounded-lg border"
        data-testid="api-request-templates-panel"
    >
        <header class="flex flex-wrap items-center gap-2 border-b p-3">
            <h3 class="mr-auto text-sm font-semibold">
                {{ t("settings.domainContextTemplates") }}
            </h3>
            <Select v-model="selectedType">
                <SelectTrigger
                    data-testid="api-request-type"
                    :aria-label="t('common.apiType')"
                    class="rounded-md border bg-background px-2 py-1 text-xs"
                >
                    <SelectValue />
                </SelectTrigger>
                <!-- task-152: 选项名最长 191px（Anthropic Messages 协议@1），触发器 155px 装不下 4 个选项
                     ⇒ 该处只有 4 项、不属 >8 项站点，保留 Select，仅给面板加下限 240px 让最长的那个完整显示
                     （208px 实测文本区只有 162px，仍裁 2 项）。 -->
                <SelectContent class="min-w-60">
                    <SelectItem v-for="type in types" :key="typeKey(type)" :value="typeKey(type)">
                        {{ formatApiType(type.apiTypeId, null, t) }}
                    </SelectItem>
                </SelectContent>
            </Select>
            <button
                v-if="!readonly"
                type="button"
                data-testid="api-request-new"
                class="rounded-md border px-3 py-1 text-xs"
                :disabled="saving || types.length === 0"
                @click="create"
            >
                {{ t("settings.apiRequest.new") }}
            </button>
        </header>
        <div class="grid min-h-80 md:grid-cols-[14rem_1fr]">
            <nav
                class="border-b p-2 md:border-b-0 md:border-r"
                :aria-label="t('settings.apiRequest.templates')"
            >
                <!-- task-964：用户层也列出实例内置（只读），行级复制成自己的可编辑模板。 -->
                <div v-if="builtinRows.length" class="mb-2 space-y-1">
                    <p class="px-3 text-xs font-semibold text-muted-foreground">
                        {{ t("settings.apiRequest.builtinSection") }}
                    </p>
                    <div
                        v-for="item in builtinRows"
                        :key="`builtin-${item.id}`"
                        class="flex items-start gap-1 rounded-md hover:bg-muted"
                        :class="{ 'bg-muted': selected?.id === item.id }"
                        :data-testid="`api-request-builtin-row-${item.id}`"
                    >
                        <button
                            type="button"
                            class="min-w-0 flex-1 rounded-md px-3 py-2 text-left text-sm"
                            @click="selectBuiltinRow(item)"
                        >
                            {{ builtinDisplayName(item) }}
                            <span class="text-xs text-muted-foreground"
                                >v{{ item.version }} · {{ statusLabel(item.status) }}</span
                            >
                        </button>
                        <button
                            v-if="!readonly"
                            type="button"
                            :data-testid="`api-request-copy-${item.id}`"
                            :title="t('settings.apiRequest.copyToMine')"
                            class="m-1 shrink-0 rounded border px-2 py-1 text-xs"
                            @click="copyBuiltin(item)"
                        >
                            {{ t("settings.apiRequest.copyToMine") }}
                        </button>
                    </div>
                </div>
                <div
                    v-for="item in latest"
                    :key="item.id"
                    class="flex items-start gap-1 rounded-md hover:bg-muted"
                    :class="{ 'bg-muted': selected?.id === item.id }"
                >
                    <button
                        type="button"
                        class="min-w-0 flex-1 rounded-md px-3 py-2 text-left text-sm"
                        @click="select(item)"
                    >
                        {{ templateDisplayName(item) }}
                        <span class="text-xs text-muted-foreground"
                            >v{{ item.version }} · {{ statusLabel(item.status) }}</span
                        >
                    </button>
                    <!-- task-964 B2：内置行保留只读，复制出新 id 的草稿；用户改副本而不是改内置。 -->
                    <button
                        v-if="isBuiltinRow(item) && !readonly"
                        type="button"
                        :data-testid="`api-request-copy-${item.id}`"
                        :title="t('settings.apiRequest.copyToMine')"
                        class="m-1 shrink-0 rounded border px-2 py-1 text-xs"
                        @click="copyBuiltin(item)"
                    >
                        {{ t("settings.apiRequest.copyToMine") }}
                    </button>
                </div>
                <!--
                    task-409 P2-2（D-949 #21 A）：空态原来只有一句话，没有出口。
                    内嵌 CTA 走**同一条 create()**，不另写创建逻辑；禁用判据与工具栏一致。
                    testid 沿用既有 api-request-* 前缀：api-request-type 被 2 个 real e2e spec 引用，
                    改名只会打断它们而没有收益。
                -->
                <div
                    v-if="latest.length === 0"
                    class="space-y-2 p-3"
                    data-testid="api-request-empty"
                >
                    <p class="text-xs text-muted-foreground">
                        {{ t("settings.apiRequest.empty") }}
                    </p>
                    <button
                        v-if="!readonly"
                        type="button"
                        data-testid="api-request-empty-create"
                        class="rounded-md border px-3 py-1 text-xs"
                        :disabled="saving || types.length === 0"
                        :title="
                            types.length === 0
                                ? t('settings.apiRequest.defaultUnavailable')
                                : undefined
                        "
                        @click="create"
                    >
                        {{ t("settings.apiRequest.new") }}
                    </button>
                </div>
            </nav>
            <div v-if="selected" class="min-w-0 space-y-3 p-4">
                <div class="flex flex-wrap items-center gap-2 text-xs">
                    <span>{{ formatApiType(selected.apiTypeId, null, t) }}</span>
                    <Select
                        :model-value="String(selected?.version ?? '')"
                        @update:model-value="
                            (value) => {
                                const found = revisions.find(
                                    (item) => item.version === Number(value),
                                );
                                if (found) select(found);
                            }
                        "
                    >
                        <SelectTrigger
                            :aria-label="t('settings.apiRequest.revisions')"
                            class="rounded border bg-background px-2 py-1"
                        >
                            <SelectValue>
                                v{{ selected?.version }} ·
                                {{
                                    statusLabel(
                                        revisions.find((item) => item.version === selected?.version)
                                            ?.status ?? "draft",
                                    )
                                }}
                            </SelectValue>
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem
                                v-for="item in revisions"
                                :key="item.version"
                                :value="String(item.version)"
                            >
                                v{{ item.version }} · {{ statusLabel(item.status) }}
                            </SelectItem>
                        </SelectContent>
                    </Select>
                </div>
                <label class="block text-xs"
                    >{{ t("settings.apiRequest.name")
                    }}<input
                        v-model="selected.name"
                        data-testid="api-request-name"
                        class="mt-1 block w-full rounded-md border bg-background px-3 py-2 text-sm disabled:opacity-60"
                        :disabled="readonly || selectedBuiltin"
                /></label>
                <label class="block text-xs"
                    >{{ t("settings.apiRequest.description")
                    }}<input
                        v-model="selected.description"
                        class="mt-1 block w-full rounded-md border bg-background px-3 py-2 text-sm disabled:opacity-60"
                        :disabled="readonly || selectedBuiltin"
                /></label>
                <div
                    v-if="!readonly && !selectedBuiltin"
                    class="flex flex-wrap gap-1"
                    :aria-label="t('settings.apiRequest.variables')"
                >
                    <button
                        v-for="name in palette"
                        :key="name"
                        type="button"
                        class="rounded border px-2 py-1 font-mono text-xs"
                        @click="insertVariable(name)"
                    >
                        {{ name }}
                    </button>
                </div>
                <label class="block text-xs"
                    >{{ t("settings.apiRequest.source")
                    }}<JsonFieldEditor
                        ref="editorRef"
                        v-model="selected.bodySource"
                        control-id="api-request-body-source"
                        test-id="api-request-body-source"
                        host-class="min-h-80 max-h-[28rem]"
                        :disabled="readonly || selectedBuiltin"
                    />
                </label>
                <ul
                    v-if="diagnostics.length"
                    role="alert"
                    class="space-y-1 text-xs text-destructive"
                >
                    <li v-for="(item, index) in diagnostics" :key="index">
                        {{ item.code }} · {{ item.path }} · {{ item.message }}
                    </li>
                </ul>
                <p class="text-xs text-muted-foreground">{{ t("settings.apiRequest.rawHelp") }}</p>
                <p
                    v-if="selectedBuiltin"
                    role="status"
                    data-testid="api-request-builtin-readonly"
                    class="text-xs text-muted-foreground"
                >
                    {{ t("settings.apiRequest.builtinReadonly") }}
                </p>
                <div v-if="!readonly && !selectedBuiltin" class="flex flex-wrap items-center gap-2">
                    <button
                        type="button"
                        data-testid="api-request-save-draft"
                        class="rounded-md border px-3 py-2 text-xs disabled:opacity-60"
                        :disabled="busy"
                        @click="save(false)"
                    >
                        {{ t("settings.apiRequest.saveDraft") }}
                    </button>
                    <button
                        type="button"
                        data-testid="api-request-publish"
                        class="rounded-md bg-primary px-3 py-2 text-xs text-primary-foreground disabled:opacity-60"
                        :disabled="busy"
                        @click="save(true)"
                    >
                        {{ t("settings.apiRequest.publish") }}
                    </button>
                    <span
                        v-if="busy"
                        role="status"
                        data-testid="api-request-saving"
                        class="text-xs text-muted-foreground"
                    >
                        {{ t("common.saving") }}
                    </span>
                </div>
                <div class="space-y-2 rounded-md border p-3" data-testid="api-request-probe">
                    <p class="text-xs font-medium">{{ t("settings.apiRequest.probeTitle") }}</p>
                    <p
                        v-if="probeConnections.length === 0"
                        data-testid="api-request-probe-no-connection"
                        class="text-xs text-muted-foreground"
                    >
                        {{ t("settings.apiRequest.probeNoConnections") }}
                    </p>
                    <template v-else>
                        <div class="flex flex-wrap items-center gap-2 text-xs">
                            <Select
                                :model-value="probeConnectionId"
                                @update:model-value="
                                    (value) => (probeConnectionId = String(value ?? ''))
                                "
                            >
                                <SelectTrigger
                                    :aria-label="t('settings.apiRequest.probeConnection')"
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
                                :aria-label="t('settings.apiRequest.probeModel')"
                                data-testid="api-request-probe-model"
                                list="api-request-probe-models"
                                :placeholder="t('settings.apiRequest.probeModel')"
                                class="w-48 rounded border bg-background px-2 py-1"
                            />
                            <datalist id="api-request-probe-models">
                                <option v-for="name in probeModels" :key="name" :value="name" />
                            </datalist>
                            <button
                                type="button"
                                data-testid="api-request-probe-run"
                                :title="t('settings.apiRequest.probeHint')"
                                class="rounded-md border px-3 py-1 text-xs disabled:opacity-60"
                                :disabled="probing || !selected?.bodySource"
                                @click="runProbe"
                            >
                                {{
                                    probing
                                        ? t("settings.apiRequest.probeRunning")
                                        : t("settings.apiRequest.probeRun")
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
                                {{ t("settings.apiRequest.probeFirst200") }}
                            </p>
                            <pre
                                data-testid="api-request-probe-body"
                                class="max-h-40 overflow-auto whitespace-pre-wrap break-all rounded bg-muted p-2"
                                >{{ probeResult.first200 || "—" }}</pre>
                        </div>
                    </template>
                </div>
            </div>
            <!-- P2-2 ①②：空态不再只说「去选 API Type」（`selectedType` 早在 onMounted 就填了首个类型，
                 叫用户去选等于让他找一个已经填好的控件），而是说清「没选中模板」并就地给新建入口。 -->
            <div v-else class="space-y-2 p-4">
                <p class="text-sm text-muted-foreground">
                    {{ t("settings.apiRequest.fallbackEmpty") }}
                </p>
                <button
                    v-if="!readonly && types.length > 0"
                    type="button"
                    data-testid="api-request-new-empty"
                    class="rounded-md border px-3 py-1 text-xs"
                    :disabled="saving"
                    @click="create"
                >
                    {{ t("settings.apiRequest.new") }}
                </button>
            </div>
        </div>
        <p v-if="error" role="alert" class="p-3 text-xs text-destructive">{{ error }}</p>
    </section>
</template>
