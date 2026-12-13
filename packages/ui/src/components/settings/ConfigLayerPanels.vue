<script setup lang="ts">
import { computed, onMounted, ref, watch, watchEffect } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import {
    useConfigStore,
    LAYER_DOMAINS,
    type ConfigDomain,
    type ConfigLayer,
} from "../../stores/config";
import ConfigDomainPanel, { type DomainField } from "./ConfigDomainPanel.vue";
import { useSettingsStore } from "../../stores/settings";

import EmbeddingSettingsPanel from "./EmbeddingSettingsPanel.vue";
import { isEmbeddingWriteLayer } from "../../services/embeddingProfile";
import ModelProviderPartition from "./ModelProviderPartition.vue";

import { getProviderInfo } from "../../types/provider";
import { parseLlmProfileValue } from "../../services/llmProviderProfile";
import { usesOwnCredential } from "./llmProfileNotices";
import { DOMAIN_LABEL_KEY } from "../../lib/settingsIa";
import ModelConfigOverridesSection from "./ModelConfigOverridesSection.vue";
import {
    CONTEXT_POLICY_DOMAIN,
    DEFAULTS_KEY,
    DEFAULTS_PREFIX,
    MODELS_KEY,
    decomposeDefaults,
    parseObjectValue,
} from "./contextPolicyForm";
import { buildDomainSchemas } from "./configLayerPanelSchemas";
import { summarizeDomain } from "./configLayerPanelDerive";
import { useConfigLayerPanelsReads } from "./useConfigLayerPanelsReads";
import { useConfigLayerPanelsSave } from "./useConfigLayerPanelsSave";

/**
 * 域清单 + 摘要 + 保存/重置 + 专用面板分派；全局设置域页共用，无 workspace 层分支。
 * 只搬代码，不改 data-testid。
 */
const props = withDefaults(
    defineProps<{
        layer: ConfigLayer;
        readonly?: boolean;
        /** 只渲染这一个域（域页用）；不传 = 整层（沿用旧行为）。 */
        domain?: ConfigDomain;
        /** 只渲染列出的域（多段）；每域仍各自 PUT 保存。清单由调用方派生。 */
        domains?: readonly ConfigDomain[];
        /** required for layer="workspace"; workspace-scoped routes take it from the path. */
        workspaceId?: string | null;
    }>(),
    { readonly: false, domain: undefined, domains: undefined, workspaceId: null },
);

const emit = defineEmits<{
    // 只有 instance 层的切层按钮会发出；工作区配置改走独立 tab，不经本事件。
    "switch-layer": [layer: "instance" | "user"];
    /** 当前域页的可编辑字段数（SettingsDomainView 的页头次量纲 M）。 */
    "editable-count": [count: number];
    /** 计数口径附注；用 additive 事件而不是改 count 形状。 */
    "editable-count-note": [note: string];
    /** 本层聚合草稿状态；页面只消费，不自己数面板。 */
    "dirty-change": [payload: { count: number; labels: string[] }];
}>();

const settings = useSettingsStore();
const t = useT(),
    configStore = useConfigStore();

/**
 * 域名文案**调用时**求值。
 *
 * 原实现是 `const domainLabels: Record<string, string> = { …: t(…) }` —— setup 期只求值一次，
 * 页面内切语言不会重算，于是 `en-US` 界面保存后 toast 出现混合文案「用户偏好 Saved」
 * （中文域名 + 英文动词）。key 表统一取 `lib/settingsIa.ts#DOMAIN_LABEL_KEY`
 * （域标签的唯一 key 来源，左栏/面包屑/域页 h2 共用），这里不再复制第二份。
 */
function domainLabel(domain: string): string {
    const key = DOMAIN_LABEL_KEY[domain as ConfigDomain];
    return key ? t(key) : domain;
}

const savingDomains = ref<Record<string, boolean>>({});

/** 保存被拒时按字段键回填服务端原文（消息自带 key；不解析边界）。 */
const serverErrorsByDomain = ref<Record<string, Record<string, string>>>({});

const visibleDomains = computed(() => {
    if (props.domains?.length) return [...props.domains];
    return props.domain ? [props.domain] : [...LAYER_DOMAINS[props.layer]];
});

/**
 * 实例专属键在下层**不再静默消失**，而是渲染成只读行 + 「仅实例层」徽标
 * （design §5.1「不隐藏该行，隐藏会让用户以为没有这项」）。可写性仍由 ConfigDomainPanel 按
 * CP meta 判定；本函数只负责「这一层该看到哪些键」。
 */
function schemaFor(domain: string): DomainField[] {
    return domainSchemas.value[domain] ?? [];
}

function envLockedFor(domain: string): Record<string, string> {
    return configStore.envOverridden[domain] ?? {};
}

/**
 * 页头「当前页可编辑 M 项」的唯一口径。
 *
 * <p>数的是「这个域页允许编辑的字段数」，不是当前渲染出的输入框数 —— 通用表单卡默认折叠
 * （ConfigDomainPanel 的 expanded=false），照 DOM 数会恒为 0；「可编辑」是能力，不是可见性。
 * 锁定（env / 管理员 / 只读 meta）与「实例专属键落到下层」都要扣掉，与 ConfigDomainPanel
 * 的 fieldReadonly / isLocked / isWritable 三个判据同源。</p>
 *
 * <p>专用面板没有统一 schema，按各自面板的字段级控件数固定折算（见注释）；连接管理页
 * 没有行内字段，记 0 ——
 * 连接是「条目」不是「字段」，两种量纲不混。</p>
 */
/**
 * `model-config` 域只出现在 instance / user 两层（层×域矩阵在 `lib/settingsIa.ts`），
 * 而本组件的 `layer` prop 是 `ConfigLayer`（含 `workspace`）。在这里收窄一次，ProviderHub 的
 * `layer` prop 就能保持两值联合，不必在组件里处理一个永远不会到来的层。
 */
const llmProviderLayer = computed<"instance" | "user">(() =>
    props.layer === "instance" ? "instance" : "user",
);

/** 读面预取（user 层覆盖 / 生效值 / Provider 目录 / 凭据标注）集中在同一个 composable 里。 */
const reads = useConfigLayerPanelsReads({
    layer: () => props.layer,
    visibleDomains: () => visibleDomains.value,
});
const {
    catalogProviders,
    userEntriesFor,
    effectiveFor,
    ensureUserLayerLoaded,
    ensureOwnCredentialFaces,
    ownCredentialFacesLoaded,
    loadProviderCatalog,
} = reads;

/** 域 → 控件清单；`t` 在 computed 里读，切语言即重算。 */
const domainSchemas = computed<Record<string, DomainField[]>>(() =>
    buildDomainSchemas(widenTranslate(t)),
);

/** 生效值按域补一次：可见域变了就补（同域只补一次，失败不画）。 */
watchEffect(() => {
    for (const domain of visibleDomains.value) void reads.ensureEffective(domain);
});

/**
 * 凭据标注的读面在本页**不一定已加载** —— SettingsDomainView 只调 `loadLayerDomains(layer)`，
 * 不调 `loadAllDomains` ⇒ `mergedConfig` 可能是空的，判据恒假、标注永远不出现。
 * 按同一纪律补一次：inflight 去重 + 失败不画标注（实现见 composable）。
 */
watch(
    () => [props.layer, props.domain] as const,
    () => {
        if (props.layer !== "instance" && (!props.domain || props.domain === "model-config")) {
            void ensureOwnCredentialFaces();
        }
    },
    { immediate: true },
);

function providerDisplayName(providerId: string): string {
    return (
        catalogProviders.value.find((provider) => provider.id === providerId)?.displayName ??
        getProviderInfo(providerId)?.name ??
        providerId
    );
}

const llmOwnCredentialNote = computed(() => {
    if (props.layer === "instance" || !ownCredentialFacesLoaded.value) return false;
    const meta = configStore.layerMeta[props.layer]?.["model-config"]?.profile;
    if (meta?.source !== "instance") return false;
    const profile = parseLlmProfileValue(configStore.mergedConfig["model-config"]?.profile);
    return usesOwnCredential(profile, configStore.providerConnections);
});
const editableFieldCount = computed<number>(() => {
    const domain = props.domain;
    if (!domain || props.readonly) return 0;
    // 连接选择（EmbeddingSettingsPanel）。：embedding 已退出工作区层 ⇒
    // 那两层**没有**可编辑字段（面板根本不渲染，见下方分派守卫），不是"渲染了但禁用"。
    if (domain === "embedding") return isEmbeddingWriteLayer(props.layer) ? 1 : 0;
    // 合并域 = 专用面板字段数 + 通用表单字段数，两者都算。
    // model-config：ProviderHub 0 + context-policy 的 typed 叶子；模板编辑已只在资源区。
    // agent-config 不再挂旧模板/角色编辑器，本域只数通用运行阈值。
    const dedicated = 0;
    const meta = configStore.layerMeta[props.layer]?.[domain] ?? {};
    const envLocked = envLockedFor(domain);
    return (
        dedicated +
        (domainSchemas.value[domain] ?? []).filter((field) => {
            const item = meta[field.key];
            if (item?.locked || item?.adminLocked) return false;
            if (item && item.writable === false) return false;
            if (field.key in envLocked) return false;
            if (
                props.layer !== "instance" &&
                (field.instanceOnly === true || item?.overridable === false)
            ) {
                return false;
            }
            return true;
        }).length
    );
});
/**
 * 计数口径附注（见 emit 声明处）。只有「静态可枚举字段数 != 该域全部可编辑项」的域才给附注；
 * 行数从**当前层已加载的值**里数，所以保存后行数变化会跟着变 —— 不写死。
 */
const editableCountNote = computed<string>(() => {
    if (props.domain !== CONTEXT_POLICY_DOMAIN || props.readonly) return "";
    const entries = configStore.layerConfig[props.layer]?.[CONTEXT_POLICY_DOMAIN] || {};
    const rows = Object.keys(parseObjectValue(entries[MODELS_KEY])).length;
    return rows > 0
        ? t("settings.ia.domainEditableCountNote", { rows })
        : t("settings.ia.domainEditableCountNoteEmpty");
});
/**
 * 域级 dirty 的聚合表（域名 → 是否含未保存编辑）。
 *
 * <p>为什么聚合放在这里而不是页面层：面板只存在于本组件的 `v-for="domain in visibleDomains"` 里，
 * 页面层拿不到面板实例；而本组件正是那个「知道当前有哪些域卡」的地方。</p>
 *
 * <p>记录的是**域名集合**而不是单个布尔：确认框要能点名「哪几域有改动」，只留一个 boolean
 * 就只能说「有未保存的改动」，用户无法判断丢掉的是什么。</p>
 */
const draftDomains = ref<Record<string, true>>({});
function onDomainDirty(domain: string, dirty: boolean) {
    const next = { ...draftDomains.value };
    if (dirty) next[domain] = true;
    else delete next[domain];
    draftDomains.value = next;
}
/**
 * 三个**专用面板**（ProviderHub / EmbeddingSettingsPanel /
 * ModelConfigOverridesSection）的脏状态也走上面这张**同一张**聚合表。
 *
 * <p>为什么不另开一张表：离开守卫消费的是「哪几域有未保存编辑」这一个集合；两张表必然漂移，
 * 而漂移的表现是「改了 A 面板却提示 B 域」或「两个都改了只提示一个」。</p>
 *
 * <p>只读层（工作区层继承/被锁）用户根本改不动 ⇒ 即使面板报了脏也不进表：否则守卫会拦住
 * 一个用户无法保存的页面（拦了也没法解除）。</p>
 */
function onPanelDirty(domain: string, dirty: boolean) {
    onDomainDirty(domain, dirty && !props.readonly);
}
const dirtyDomainLabels = computed(() =>
    visibleDomains.value.filter((domain) => draftDomains.value[domain]).map(domainLabel),
);
watch(
    dirtyDomainLabels,
    (labels) => emit("dirty-change", { count: labels.length, labels: [...labels] }),
    { immediate: true, deep: true },
);

watchEffect(() => emit("editable-count", editableFieldCount.value));
watchEffect(() => emit("editable-count-note", editableCountNote.value));

/**
 * user-preference.language 是 settings store 的**薄皮肤** ——
 * 显示值取 settings.language，不进 CP payload。
 * CP config 里的同名键此后无写方。
 */
function entriesFor(domain: string): Record<string, string> {
    const entries = configStore.layerConfig[props.layer][domain] || {};
    // `defaults` 是一段 JSON 文本，面板按「一个 key 一个控件」渲染，
    // 所以这里把它摊成 `defaults.<leaf>` 的扁平行；写回时由 composeContextPolicyPayload 合回。
    if (domain === CONTEXT_POLICY_DOMAIN) {
        const out: Record<string, string> = {};
        for (const [leaf, text] of Object.entries(decomposeDefaults(entries[DEFAULTS_KEY]))) {
            out[DEFAULTS_PREFIX + leaf] = text;
        }
        return out;
    }
    if (domain !== "user-preference") return entries;
    return { ...entries, language: settings.language };
}

onMounted(() => {
    void loadProviderCatalog();
    void configStore.fetchModels();
    if (props.layer === "instance") void ensureUserLayerLoaded();
});

// 从别的层切到实例层时也要有覆盖数据（首次进入实例页由 onMounted 负责）。
watch(
    () => props.layer,
    (layer) => {
        if (layer === "instance") void ensureUserLayerLoaded();
    },
);

async function reloadLayer() {
    await configStore.loadLayerDomains(
        props.layer,
        props.layer === "workspace" ? { workspaceId: props.workspaceId } : {},
    );
}

/** 折叠态摘要：取值与文案规则都在 `configLayerPanelDerive`（本文件只绑定当前层）。 */
function generateSummary(domain: string): string {
    return summarizeDomain({
        domain,
        entries: configStore.layerConfig[props.layer][domain] || {},
        language: settings.language,
        providerDisplayName,
        t: widenTranslate(t),
    });
}

/**
 * 保存 / 重置动作在 \`useConfigLayerPanelsSave\` 里（同一套判据：空 payload 跳过、服务端原文按键回填、
 * 错误面走 \`presentCauseError\` 的 toast 分支）；本组件只提供当前层、当前值与反馈通道。
 */
const { handleSave, handleReset } = useConfigLayerPanelsSave({
    layer: () => props.layer,
    workspaceId: () => props.workspaceId,
    store: () => configStore,
    settings: () => settings,
    t: widenTranslate(t),
    schemas: () => domainSchemas.value,
    labelOf: domainLabel,
    saving: savingDomains,
    setServerErrors: (domain, mapped) => {
        serverErrorsByDomain.value = { ...serverErrorsByDomain.value, [domain]: mapped };
    },
    reload: reloadLayer,
    entriesOf: (domain) => configStore.layerConfig[props.layer][domain] || {},
});
</script>

<template>
    <!-- 外层 `div` 只为**页内锚点**服务（`#settings-domain-<域>`），组页的分段导航
         直接跳到这一段；单域页也带同一个 id，所以同一套锚点两处都成立。`scroll-mt-14` 让跳转后
         段落不被粘性页头顶掉。 -->
    <div
        v-for="domain in visibleDomains"
        :key="domain"
        :id="'settings-domain-' + domain"
        class="scroll-mt-14"
    >
        <!-- model-config 合并为「模型提供方」分区；旧 ProfilePanel 已退役。 -->
        <template v-if="domain === 'model-config'">
            <ModelProviderPartition
                :layer="llmProviderLayer"
                :readonly="readonly"
                :own-credential-note="llmOwnCredentialNote"
                @dirty="onPanelDirty(domain, $event)"
            />
            <ConfigDomainPanel
                :domain="domain"
                :server-errors="serverErrorsByDomain[domain] || {}"
                :title="t('settings.ia.modelSectionContext')"
                :entries="entriesFor(domain)"
                :summary="generateSummary(domain)"
                :schema="schemaFor(domain)"
                :env-locked="envLockedFor(domain)"
                :meta="configStore.layerMeta[layer][domain] || {}"
                :layer="layer"
                :note="t('settings.ia.modelSectionContextHint')"
                :readonly="readonly"
                :user-entries="userEntriesFor(domain)"
                :effective="effectiveFor(domain)"
                @save="handleSave(domain, $event)"
                @reset="handleReset(domain, $event)"
                @dirty="onDomainDirty(domain, $event)"
            >
                <template #subsections>
                    <ModelConfigOverridesSection
                        :models-raw="(configStore.layerConfig[layer][domain] || {}).models || ''"
                        :readonly="readonly"
                        :saving="savingDomains[domain] || false"
                        @save="handleSave(domain, $event)"
                        @dirty="onPanelDirty(domain, $event)"
                    />
                </template>
            </ConfigDomainPanel>
        </template>
        <template v-else-if="domain === 'agent-config'">
            <ConfigDomainPanel
                :domain="domain"
                :server-errors="serverErrorsByDomain[domain] || {}"
                :title="domainLabel(domain)"
                :entries="entriesFor(domain)"
                :summary="generateSummary(domain)"
                :schema="schemaFor(domain)"
                :env-locked="envLockedFor(domain)"
                :meta="configStore.layerMeta[layer][domain] || {}"
                :layer="layer"
                :readonly="readonly"
                :user-entries="userEntriesFor(domain)"
                :effective="effectiveFor(domain)"
                @save="handleSave(domain, $event)"
                @reset="handleReset(domain, $event)"
                @dirty="onDomainDirty(domain, $event)"
            />
        </template>
        <!-- 实例层同样走专用面板（profile 单元）；旧通用表单的 model/dimensions
             两键不在 CP schema 里（validateEmbeddingLayer 只收 profile），是必 400 的错配。
             **工作区层不渲染这一块** —— 那里的 PUT 必得 400（域已退出工作区层），
             而卡级要求是「前端不画不该做的按钮」，不是「画了再禁用」。`isEmbeddingWriteLayer` 是
             同一条判据的机器形式（矩阵改回来时这里会自动恢复）。 -->
        <template v-else-if="domain === 'embedding' && isEmbeddingWriteLayer(layer)">
            <EmbeddingSettingsPanel
                :layer="layer"
                :saving="savingDomains[domain] || false"
                :readonly="readonly"
                @dirty="onPanelDirty(domain, $event)"
            />
        </template>
        <!--  第二道保险：embedding 落到**非写层**（workspace / workspace-default）时
             整块不渲染 —— 既不挂 EmbeddingSettingsPanel，也**不许落回**下面的通用
             ConfigDomainPanel。
             该域在这两层已退出矩阵 ⇒ 页面本就不可达；这一支是给「将来矩阵被改回 / 有人绕过路由直挂」
             留的机器判据，不是产品路径。 -->
        <template v-else-if="domain === 'embedding'" />
        <ConfigDomainPanel
            v-else
            :domain="domain"
            :server-errors="serverErrorsByDomain[domain] || {}"
            :title="domainLabel(domain)"
            :entries="entriesFor(domain)"
            :summary="generateSummary(domain)"
            :schema="schemaFor(domain)"
            :env-locked="envLockedFor(domain)"
            :meta="configStore.layerMeta[layer][domain] || {}"
            :layer="layer"
            :readonly="readonly"
            :user-entries="userEntriesFor(domain)"
            :effective="effectiveFor(domain)"
            @save="handleSave(domain, $event)"
            @reset="handleReset(domain, $event)"
            @dirty="onDomainDirty(domain, $event)"
        />
    </div>
</template>
