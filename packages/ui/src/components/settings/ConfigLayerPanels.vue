<script setup lang="ts">
import { computed, onMounted, ref, watch, watchEffect } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import {
    useConfigStore,
    LAYER_DOMAINS,
    type ConfigDomain,
    type ConfigLayer,
} from "../../stores/config";
import ConfigDomainPanel, { type DomainField } from "./ConfigDomainPanel.vue";
import { useSettingsStore } from "../../stores/settings";
import { DEFAULT_LOCALE, SUPPORTED_LOCALES } from "../../i18n/locale";
import type { Language } from "../../types";
import AgentTemplatesPanel from "./AgentTemplatesPanel.vue";
import ContextTemplatesPanel from "./ContextTemplatesPanel.vue";
import EmbeddingSettingsPanel from "./EmbeddingSettingsPanel.vue";
import { isEmbeddingWriteLayer } from "../../services/embeddingProfile";
import ModelProviderPartition from "./ModelProviderPartition.vue";
import { logger } from "../../lib/logger";
import { causeErrorToastText } from "../../lib/errorMessages";
import { getProviderInfo } from "../../types/provider";
import type { ProviderDefinition } from "../../types/providerConnection";
import { listProviderCatalog } from "../../services/providerConnectionService";
import { parseLlmProfileValue } from "../../services/llmProviderProfile";
import { usesOwnCredential } from "./llmProfileNotices";
import { DOMAIN_LABEL_KEY } from "../../lib/settingsIa";
import ModelConfigOverridesSection from "./ModelConfigOverridesSection.vue";
import {
    CONTEXT_POLICY_DOMAIN,
    DEFAULTS_KEY,
    DEFAULTS_PREFIX,
    MODELS_KEY,
    composeDefaults,
    defaultsLeaves,
    decomposeDefaults,
    parseObjectValue,
    valueToText,
} from "./contextPolicyForm";

/**
 * PLAN-0560 T2.4: 域清单 + 摘要 + 保存/重置 + 专用面板分派；全局设置域页共用，无 workspace 层分支。
 * 只搬代码，不改 data-testid。
 */
const props = withDefaults(
    defineProps<{
        layer: ConfigLayer;
        readonly?: boolean;
        /** PLAN-0752 T1.2：只渲染这一个域（域页用）；不传 = 整层（沿用旧行为）。 */
        domain?: ConfigDomain;
        /**
         * task-227「合页不合域」：**只渲染列出的这几个域**（模型配置组页用，一页三段）。
         * 与 `domain` 的区别只是粒度：`domain` 是单段、`domains` 是多段，两者都不改变
         * 「每个域各自保存」的语义（保存仍按域 PUT，见 handleSave(domain)）。
         * **清单由调用方从 settingsIa 派生**，本组件不再写第二份域名单。
         */
        domains?: readonly ConfigDomain[];
        /** task-1863: required for layer="workspace"; workspace-scoped routes take it from the path. */
        workspaceId?: string | null;
    }>(),
    { readonly: false, domain: undefined, domains: undefined, workspaceId: null },
);

const emit = defineEmits<{
    // 只有 instance 层的切层按钮会发出；task-253 起 go-workspace 引导已随工作区配置 tab 移除。
    "switch-layer": [layer: "instance" | "user"];
    /** task-157：当前域页的可编辑字段数（SettingsDomainView 的页头次量纲 M）。 */
    "editable-count": [count: number];
    /**
     * task-285：计数的**口径附注**。`editableFieldCount` 只数静态可枚举字段，而
     * `model-config.models` 是行数随数据变化的子表 —— 光给 13 会让读者以为 13 就是全部。
     * 用第二个事件而不是把 count 改成对象：既有断言都断言在数字上，改形状会把别的域的读数
     * 一起打碎（additive 才不伤）。
     */
    "editable-count-note": [note: string];
    /**
     * task-190 J1：本层**聚合后的**草稿状态（哪些域有未保存编辑）。页面层据此决定是否挂
     * 路由离开守卫与 beforeunload —— 判据只在这里汇总，页面层不自己数面板。
     */
    "dirty-change": [payload: { count: number; labels: string[] }];
}>();

const settings = useSettingsStore();
const { t } = useI18n(),
    configStore = useConfigStore();

/**
 * task-47：域名文案**调用时**求值。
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

/**
 * task-31：实例层「被个人层覆盖」徽标的数据面。
 *
 * <p>面板（ConfigDomainPanel）只负责渲染，**拉取只在这里做一次**：当前查看者的 user 层
 * 与实例层同域同键都有行 ⇒ 实例默认值对这个用户不生效。为什么要自己拉：ConfigKeyMeta
 * 没有覆盖人字段（docs/api/openapi.yaml:3093-3094 的做法是「读 merged 生效值 + 用
 * layer=user 检测覆盖」），所以覆盖关系只能由 UI 比两份层数据得出。</p>
 *
 * <p>为什么失败时不画徽标：userEntries 为 undefined 表示「不知道」；把「不知道」画成
 * 「没有覆盖」正是本卡要修的缺陷类（用户改了用户层，实例页却看不出被覆盖）。</p>
 */
const userLayerLoaded = ref(false);
let userLayerInFlight: Promise<void> | null = null;

async function ensureUserLayerLoaded(): Promise<void> {
    if (userLayerLoaded.value) return;
    userLayerInFlight ??= configStore
        .loadLayerDomains("user")
        .then(
            () => {
                userLayerLoaded.value = true;
            },
            (e: unknown) => {
                logger.warn("user layer prefetch failed, override badges stay hidden", e);
            },
        )
        .finally(() => {
            userLayerInFlight = null;
        });
    await userLayerInFlight;
}

/** 只在实例层用得上：用户层自己看自己没有「被覆盖」可言。 */
function userEntriesFor(domain: ConfigDomain): Record<string, string> | undefined {
    if (props.layer !== "instance" || !userLayerLoaded.value) return undefined;
    return configStore.layerConfig.user[domain] ?? {};
}

/**
 * PLAN-0503 T2.1: the provider list comes from the CP catalog; the builtin
 * list is only the offline fallback (its own comment declares the catalog as
 * the authoritative source).
 */
const catalogProviders = ref<ProviderDefinition[]>([]);

/** task-125：语言显示名只有 id → i18n key 映射；清单本体永远是 SUPPORTED_LOCALES。 */
const LANGUAGE_LABEL_KEY: Record<Language, string> = {
    "zh-Hans": "settings.languageZh",
    en: "settings.languageEn",
};

/** task-170 / F-11：日志级别是 CP 值（INFO/...），正文给中文名，值仍用原文。 */
const LOG_LEVEL_LABEL_KEY: Record<string, string> = {
    TRACE: "settings.logLevelTrace",
    DEBUG: "settings.logLevelDebug",
    INFO: "settings.logLevelInfo",
    WARN: "settings.logLevelWarn",
    ERROR: "settings.logLevelError",
};
function levelLabel(level: string): string {
    // CP 的 enum 同时允许大写与小写（logging.json: INFO/info），词表按大写键归一。
    const key = LOG_LEVEL_LABEL_KEY[level.toUpperCase()];
    return key ? t(key) : level;
}
function levelOptions(): Array<{ label: string; value: string }> {
    return ["TRACE", "DEBUG", "INFO", "WARN", "ERROR"].map((level) => ({
        label: levelLabel(level),
        value: level,
    }));
}
/**
 * task-1022：布尔枚举人话化。旧标签直接写 wire 值 `true` / `false`，与来源短语拼起来会变成
 * 「true（代码默认）」——用户读不懂；改成「开启 / 关闭」后同一处渲染为「开启（代码默认）」。
 * 值（value）仍是 CP 的 wire 值，展示层单独改词不影响读写语义。
 */
function boolOptions(): { label: string; value: string }[] {
    return [
        { label: t("settings.boolValueTrue"), value: "true" },
        { label: t("settings.boolValueFalse"), value: "false" },
    ];
}

function providerDisplayName(providerId: string): string {
    return (
        catalogProviders.value.find((provider) => provider.id === providerId)?.displayName ??
        getProviderInfo(providerId)?.name ??
        providerId
    );
}

/**
 * task-285：`model-config` 的控件按 catalog 的 typed 叶子生成，**不再手写两个 JSON 框**。
 *
 * <p>用户原话：「压缩为什么用的是 JSON 呀？它不是就一个值就可以了吗？」——`defaults` 不是「一个值」，
 * 它是装了 13 个类型化键的包；**控件清单必须来自 `configSchemaCatalog`**（生成物，真源是 CP 的
 * `config-schemas/model-config.json`），在这里手抄第二份就等于新造一个会漂的 SSOT。</p>
 *
 * <p>两处「为什么不是全都有范围校验」是**实测**不是取舍：`ConfigDomainPanel.numberRule` 的判据是
 * `Number.isInteger(num) && num >= 1 && num <= max`，所以 ①小数键（三个比例）套上去会恒红；
 * ②`keepRecentMessages` 的 CP 下界是 **0**，套上去会把合法的 0 判错。故只给「下界 ≥1 的整数键」
 * 加 `max`，其余交给 CP 校验（越界返回 400，UI 显示服务端错误）。</p>
 */
const CTX_POLICY_MAX: Record<string, number> = {
    agentsMdMaxBytes: 262144,
    envMaxBytes: 65536,
    maxInputTokens: 10000000,
    pruneWindowChars: 2000000,
    maxConsecutiveIneffective: 10,
    summaryTimeoutMs: 60000,
};

function ctxPolicySummaryProviderLabel(value: string): string {
    return value === "llm"
        ? t("settings.ctxSummaryProviderLlm")
        : t("settings.ctxSummaryProviderRule");
}

function ctxPolicyFields(): DomainField[] {
    return defaultsLeaves().map((leaf) => {
        const label = t(`settings.ctx.${leaf.key}`);
        const key = DEFAULTS_PREFIX + leaf.key;
        if (leaf.type === "boolean") return { key, label, type: "select", options: boolOptions() };
        if (leaf.type === "enum") {
            return {
                key,
                label,
                type: "select",
                options: (leaf.enumValues ?? []).map((option) => ({
                    label: ctxPolicySummaryProviderLabel(option.value),
                    value: option.value,
                })),
            };
        }
        if (leaf.type === "integer" || leaf.type === "number") {
            const max = CTX_POLICY_MAX[leaf.key];
            // 布尔字段这里用 select + boolOptions：本文件既有布尔键（useRegistry / useSupervisor /
            // providerRequestFingerprintEnabled）都是这个形态，保持一致；不新引入 Switch 控件类型
            // 是为了不碰 ConfigDomainPanel 的渲染分支（task-286 正在改那一段，交界处已划死）。
            return max === undefined
                ? { key, label, type: "number" }
                : { key, label, type: "number", max };
        }
        return { key, label, type: "text" };
    });
}

const domainSchemas = computed<Record<string, DomainField[]>>(() => ({
    // task-1411：`model-config` 是 llm-provider + context-policy + api-request-templates 的合并域。
    // PLAN-0523 T3.6 (决策 #13)：profile / 每模型 modelParams 由「模型提供方」分区（ProviderHub）就地编辑，
    // 所以这里只给 **context-policy 那一半**的字段。
    // task-285：`defaults` 的 13 个类型化键逐个给控件；`models` 是按模型覆盖子表，
    // 由下方 <ModelConfigOverridesSection> 渲染（**不在这里出现**，所以本域没有 json 字段了）。
    "model-config": ctxPolicyFields(),
    "approval-policy": [
        {
            key: "mode",
            label: t("settings.fieldApprovalMode"),
            type: "select",
            options: [
                { label: t("settings.approvalModeManual"), value: "manual" },
                { label: t("settings.approvalModeAuto"), value: "auto" },
            ],
        },
        {
            key: "askActionClasses",
            label: t("settings.fieldApprovalAskActionClasses"),
            type: "json",
        },
    ],
    "job-policy": [
        { key: "defaultTimeoutSecs", label: t("settings.fieldDefaultTimeoutSecs"), type: "number" },
        { key: "maxTimeoutSecs", label: t("settings.fieldMaxTimeoutSecs"), type: "number" },
    ],
    rag: [
        { key: "chunkSize", label: t("settings.fieldChunkSize"), type: "number" },
        { key: "chunkOverlap", label: t("settings.fieldChunkOverlap"), type: "number" },
        { key: "topK", label: t("settings.fieldTopK"), type: "number" },
        { key: "minScore", label: t("settings.fieldMinScore"), type: "number" },
    ],
    "agent-config": [
        {
            key: "useRegistry",
            label: t("settings.fieldUseRegistry"),
            type: "select",
            options: boolOptions(),
        },
        {
            key: "useSupervisor",
            label: t("settings.fieldUseSupervisor"),
            type: "select",
            options: boolOptions(),
        },
        // PLAN-0679 B-1: provider-layer request fingerprint switch (workspace-writable,
        // default true); independent from the context-fingerprint key.
        {
            key: "providerRequestFingerprintEnabled",
            label: t("settings.fieldProviderRequestFingerprint"),
            type: "select",
            options: boolOptions(),
        },
        { key: "workersDir", label: t("settings.fieldWorkersDir"), type: "text" },
        {
            key: "instructions",
            label: t("settings.fieldInstructions"),
            type: "textarea",
            instanceOnly: true,
        },
        {
            key: "systemToolTimeoutS",
            label: t("settings.fieldSystemToolTimeout"),
            type: "number",
            max: 30,
        },
        { key: "toolOutputLimitBytes", label: t("settings.fieldToolOutputLimit"), type: "number" },
        // PLAN-0492: ChatRun 累计预算（值键 user/workspace 可写；*Ceiling 仅 instance
        // 层可写，0 = 不钳制；runMaxTokens 当前观测模式）。
        { key: "runMaxTurns", label: t("settings.fieldRunMaxTurns"), type: "number" },
        {
            key: "runMaxElapsedSeconds",
            label: t("settings.fieldRunMaxElapsedSeconds"),
            type: "number",
        },
        { key: "runMaxTokens", label: t("settings.fieldRunMaxTokens"), type: "number" },
        {
            key: "runMaxTurnsCeiling",
            label: t("settings.fieldRunMaxTurnsCeiling"),
            type: "number",
            instanceOnly: true,
        },
        {
            key: "runMaxElapsedSecondsCeiling",
            label: t("settings.fieldRunMaxElapsedSecondsCeiling"),
            type: "number",
            instanceOnly: true,
        },
        {
            key: "runMaxTokensCeiling",
            label: t("settings.fieldRunMaxTokensCeiling"),
            type: "number",
            instanceOnly: true,
        },
        // PLAN-0493: 语义重复/无进展检测阈值与窗口（值键 user/workspace 可写；
        // escalate/window 的 *Ceiling 仅 instance 层可写，0 = 不钳制）。
        { key: "loopRepeatWarn", label: t("settings.fieldLoopRepeatWarn"), type: "number" },
        { key: "loopRepeatRefuse", label: t("settings.fieldLoopRepeatRefuse"), type: "number" },
        {
            key: "loopRepeatEscalate",
            label: t("settings.fieldLoopRepeatEscalate"),
            type: "number",
        },
        { key: "loopErrorRunWarn", label: t("settings.fieldLoopErrorRunWarn"), type: "number" },
        {
            key: "loopErrorRunEscalate",
            label: t("settings.fieldLoopErrorRunEscalate"),
            type: "number",
        },
        {
            key: "loopStaleResultWarn",
            label: t("settings.fieldLoopStaleResultWarn"),
            type: "number",
        },
        {
            key: "loopStaleResultEscalate",
            label: t("settings.fieldLoopStaleResultEscalate"),
            type: "number",
        },
        { key: "loopWindowSize", label: t("settings.fieldLoopWindowSize"), type: "number" },
        {
            key: "loopRepeatEscalateCeiling",
            label: t("settings.fieldLoopRepeatEscalateCeiling"),
            type: "number",
            instanceOnly: true,
        },
        {
            key: "loopErrorRunEscalateCeiling",
            label: t("settings.fieldLoopErrorRunEscalateCeiling"),
            type: "number",
            instanceOnly: true,
        },
        {
            key: "loopStaleResultEscalateCeiling",
            label: t("settings.fieldLoopStaleResultEscalateCeiling"),
            type: "number",
            instanceOnly: true,
        },
        {
            key: "loopWindowSizeCeiling",
            label: t("settings.fieldLoopWindowSizeCeiling"),
            type: "number",
            instanceOnly: true,
        },
    ],
    "agent-profile": [{ key: "userName", label: t("settings.fieldUserName"), type: "text" }],
    "user-preference": [
        {
            key: "theme",
            label: t("settings.fieldTheme"),
            type: "select",
            options: [
                { label: t("settings.light"), value: "light" },
                { label: t("settings.dark"), value: "dark" },
                { label: t("settings.system"), value: "system" },
            ],
        },
        {
            key: "language",
            label: t("settings.language"),
            type: "select",
            // task-125 / D-899：选项由 SSOT 派生，不写死两条；与 theme 同为 select（既有惯例）。
            options: SUPPORTED_LOCALES.map((locale) => ({
                label: t(LANGUAGE_LABEL_KEY[locale]),
                value: locale,
            })),
        },
    ],
    logging: [
        {
            key: "logLevel",
            label: t("settings.fieldLogLevel"),
            type: "select",
            options: levelOptions(),
        },
        {
            key: "levelAgent",
            label: t("settings.fieldLevelAgent"),
            type: "select",
            options: levelOptions(),
        },
        {
            key: "levelCp",
            label: t("settings.fieldLevelCp"),
            type: "select",
            options: levelOptions(),
        },
        {
            key: "levelRuntime",
            label: t("settings.fieldLevelRuntime"),
            type: "select",
            options: levelOptions(),
        },
        {
            key: "levelUi",
            label: t("settings.fieldLevelUi"),
            type: "select",
            options: levelOptions(),
        },
        {
            key: "centralTelemetryEnabled",
            label: t("settings.fieldCentralTelemetryEnabled"),
            type: "select",
            options: boolOptions(),
        },
    ],
}));

const savingDomains = ref<Record<string, boolean>>({});

/** task-1523a：保存被拒时按字段键回填服务端原文（消息自带 key；不解析边界）。 */
const serverErrorsByDomain = ref<Record<string, Record<string, string>>>({});

const visibleDomains = computed(() => {
    if (props.domains?.length) return [...props.domains];
    return props.domain ? [props.domain] : [...LAYER_DOMAINS[props.layer]];
});

/**
 * PLAN-0752 T3.2：实例专属键在下层**不再静默消失**，而是渲染成只读行 + 「仅实例层」徽标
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
 * task-157：页头「当前页可编辑 M 项」的唯一口径。
 *
 * <p>数的是「这个域页允许编辑的字段数」，不是当前渲染出的输入框数 —— 通用表单卡默认折叠
 * （ConfigDomainPanel 的 expanded=false），照 DOM 数会恒为 0；「可编辑」是能力，不是可见性。
 * 锁定（env / 管理员 / 只读 meta）与「实例专属键落到下层」都要扣掉，与 ConfigDomainPanel
 * 的 fieldReadonly / isLocked / isWritable 三个判据同源。</p>
 *
 * <p>专用面板没有统一 schema，按各自面板的字段级控件数固定折算（见注释）；连接管理页
 * （model-config 的 ProviderHub，实例层与用户层同一个组件 —— task-284）没有行内字段，记 0 ——
 * 连接是「条目」不是「字段」，两种量纲不混。</p>
 */
/**
 * task-284：`model-config` 域只出现在 instance / user 两层（层×域矩阵在 `lib/settingsIa.ts`），
 * 而本组件的 `layer` prop 是 `ConfigLayer`（含 `workspace`）。在这里收窄一次，ProviderHub 的
 * `layer` prop 就能保持两值联合，不必在组件里处理一个永远不会到来的层。
 */
const llmProviderLayer = computed<"instance" | "user">(() =>
    props.layer === "instance" ? "instance" : "user",
);
/**
 * task-386（D-1232）：消费层（非实例层）展示实例模型时标注「此模型将使用你自己的凭据」。
 * 三个条件缺一不可：① 该层 profile 的 source 是 instance（真的在消费实例模型）；
 * ② 生效 profile 取 mergedConfig（无 layer 合并读面，非管理员可读；**不读 layerConfig.instance**，
 * 非管理员 403）；③ 用户自己有同 (providerId, connectionKey) 的 USER 连接且 enabled ∧ READY。
 * 判据函数与 CP T1.5 语义对齐，见 llmProfileNotices.ts（不复用 ProviderHub.defaultConnection）。
 */
/**
 * task-386（D-1232）：标注要的两个读面在本页**不一定已加载** —— SettingsDomainView 只调
 * `loadLayerDomains(layer)`（:183），不调 `loadAllDomains` ⇒ `mergedConfig` 可能是空的，
 * 判据就会恒假、标注永远不出现（这类「功能看起来做了但页面里从不渲染」正是本卡要防的）。
 * 按 task-31 的同一纪律补一次：inflight 去重 + **失败不画标注**（「不知道」不能画成「没有」）。
 * 只补 model-config 一个域的合并读面（`GET /config/model-config`，非管理员白名单内，
 * 不读 `layerConfig.instance` —— 非管理员 403），写回 store 的 mergedConfig 缓存
 * （与 loadAllDomains 的落点一致），不引入第二份状态。
 */
const ownCredentialFacesLoaded = ref(false);
let ownCredentialInFlight: Promise<void> | null = null;

async function ensureOwnCredentialFaces(): Promise<void> {
    if (props.layer === "instance" || ownCredentialFacesLoaded.value) return;
    ownCredentialInFlight ??= Promise.all([
        configStore.fetchDomain("model-config").then((entries) => {
            configStore.mergedConfig["model-config"] = entries;
        }),
        configStore.loadProviderConnections(),
    ])
        .then(
            () => {
                ownCredentialFacesLoaded.value = true;
            },
            (e: unknown) => {
                logger.warn(
                    "model-config merged/connections prefetch failed, credential note stays hidden",
                    e,
                );
            },
        )
        .finally(() => {
            ownCredentialInFlight = null;
        });
    await ownCredentialInFlight;
}

watch(
    () => [props.layer, props.domain] as const,
    () => {
        if (props.layer !== "instance" && (!props.domain || props.domain === "model-config")) {
            void ensureOwnCredentialFaces();
        }
    },
    { immediate: true },
);

/**
 * task-155：**生效值**读面（`GET /config/{domain}` 合并结果），按域补一次。
 *
 * <p>设置页只调 `loadLayerDomains(layer)`，而层读面**只含显式覆盖行** ⇒ 没有本层行的键在下拉里
 * 一片空白：用户看不出继承了什么，也看不出这个域到底配没配（task-139 D1 实测 19 个下拉里 17 个空）。</p>
 *
 * <p>与 task-386 的 `ensureOwnCredentialFaces` 同一条纪律：按域 inflight 去重、写回 store 的
 * `mergedConfig`（与 `loadAllDomains` 同一落点，不引入第二份状态）、**失败不画** ——
 * 把「不知道」画成「没有生效值」就是本卡要修的同一类缺陷。命中 `mergedConfig` 缓存则不发请求。</p>
 */
const effectiveByDomain = ref<Record<string, Record<string, string>>>({});
const effectiveInFlight = new Set<string>();
/** 完全走专用面板、没有通用下拉的域：不预取（embedding 由自己的面板负责）。 */
const NO_GENERIC_SELECT_DOMAINS: ReadonlySet<string> = new Set(["embedding"]);

/**
 * 合并读面里的键与面板字段键可能不同构：`model-config` 存的是 `defaults` 这一个 JSON，
 * 而字段键是 `defaults.<leaf>`（`ctxPolicyFields()` 由 `defaultsLeaves()` 展开）。
 * 这里用与保存侧同一个 `decomposeDefaults` 展平，避免两处各写一份拆解逻辑。
 */
function flattenEffective(domain: string, raw: Record<string, string>): Record<string, string> {
    if (domain !== CONTEXT_POLICY_DOMAIN) return { ...raw };
    const flat: Record<string, string> = {};
    for (const [key, value] of Object.entries(raw)) {
        if (key !== DEFAULTS_KEY) flat[key] = value;
    }
    for (const [leaf, value] of Object.entries(decomposeDefaults(raw[DEFAULTS_KEY]))) {
        flat[DEFAULTS_PREFIX + leaf] = value;
    }
    return flat;
}

async function ensureEffective(domain: string): Promise<void> {
    if (effectiveByDomain.value[domain] || effectiveInFlight.has(domain)) return;
    if (NO_GENERIC_SELECT_DOMAINS.has(domain)) return;
    const cached = configStore.mergedConfig[domain];
    if (cached) {
        effectiveByDomain.value = {
            ...effectiveByDomain.value,
            [domain]: flattenEffective(domain, cached),
        };
        return;
    }
    effectiveInFlight.add(domain);
    try {
        const entries = await configStore.fetchDomain(domain);
        configStore.mergedConfig[domain] = entries;
        effectiveByDomain.value = {
            ...effectiveByDomain.value,
            [domain]: flattenEffective(domain, entries),
        };
    } catch (e: unknown) {
        logger.warn(`config ${domain} merged read failed, effective value stays unlabelled`, e);
    } finally {
        effectiveInFlight.delete(domain);
    }
}

/**
 * 传给 `ConfigDomainPanel` 的生效值：`undefined` = 还没拿到（未加载 / 失败 / 无此面板），
 * 面板据此维持旧渲染；空对象 = 拿到了但该域没有任何生效值，面板显示「未设置」而不是空白。
 */
function effectiveFor(domain: string): Record<string, string> | undefined {
    return effectiveByDomain.value[domain];
}

watchEffect(() => {
    for (const domain of visibleDomains.value) void ensureEffective(domain);
});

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
    // 连接选择（EmbeddingSettingsPanel）。D-1122 / T2.4：embedding 已退出工作区层 ⇒
    // 那两层**没有**可编辑字段（面板根本不渲染，见下方分派守卫），不是"渲染了但禁用"。
    if (domain === "embedding") return isEmbeddingWriteLayer(props.layer) ? 1 : 0;
    // task-1411：合并域 = 专用面板字段数 + 通用表单字段数，两者都算。
    // model-config：ProviderHub 0 + API 请求模板 3（类型/名称/正文）+ context-policy 的 typed 叶子。
    // agent-config：智能体模板 7（名称/描述/prompt/工具模式/角色/provider/model）+ 运行阈值。
    const dedicated = domain === "model-config" ? 3 : domain === "agent-config" ? 7 : 0;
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
 * task-190 J1：域级 dirty 的聚合表（域名 → 是否含未保存编辑）。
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
 * task-26：五个**专用面板**（ProviderHub / AgentTemplatesPanel / ContextTemplatesPanel /
 * EmbeddingSettingsPanel / ModelConfigOverridesSection）的脏状态也走上面这张**同一张**聚合表。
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
 * task-125（D-899，方案 B）：user-preference.language 是 settings store 的**薄皮肤** ——
 * 显示值取 settings.language（localStorage SSOT，PLAN-0602 唯一状态机），不进 CP payload。
 * CP config 里的同名键此后无写方（BL-573 的「假可操作性」由本改动关闭）。
 */
function entriesFor(domain: string): Record<string, string> {
    const entries = configStore.layerConfig[props.layer][domain] || {};
    // task-285：`defaults` 是一段 JSON 文本，面板按「一个 key 一个控件」渲染，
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

/**
 * task-1411：合并域的模板面板只拿**模板键**。
 *
 * <p>为什么必须过滤：`ContextTemplatesPanel` 保存时是 `{ ...props.entries, templates }`。
 * 并域前 `entries` 就是 api-request-templates 那一个域，整份回写无害；并域后整份会带上
 * provider/defaults/models 等其它面板的键 ⇒ 一次模板保存变成整域覆盖，**保存粒度变粗**
 * （违反卡面要求 6）。这里只传模板键，面板的 spread 自然只剩自己的面。</p>
 */
function templatesEntriesFor(domain: string): Record<string, string> {
    const entries = configStore.layerConfig[props.layer][domain] || {};
    return typeof entries.templates === "string" ? { templates: entries.templates } : {};
}

async function loadProviderCatalog() {
    try {
        const response = await listProviderCatalog();
        catalogProviders.value = response.providers ?? [];
    } catch (e) {
        logger.warn("Provider catalog load failed, using builtin fallback", e);
        catalogProviders.value = [];
    }
}

onMounted(() => {
    void loadProviderCatalog();
    void configStore.fetchModels();
    if (props.layer === "instance") void ensureUserLayerLoaded();
});

// task-31：从别的层切到实例层时也要有覆盖数据（首次进入实例页由 onMounted 负责）。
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

function generateSummary(domain: string): string {
    const entries = configStore.layerConfig[props.layer][domain] || {};
    if (Object.keys(entries).length === 0) return "";
    if (domain === "model-config") {
        // PLAN-0504: summarize the resolved profile unit (legacy fields retired).
        const profile = parseLlmProfileValue(entries["profile"]);
        if (!profile) return "";
        const provider = providerDisplayName(profile.providerId);
        return `${provider} / ${profile.model}`;
    }
    if (domain === "rag") {
        const cs = entries["chunkSize"],
            tk = entries["topK"];
        return [cs && `chunk: ${cs}`, tk && `topK: ${tk}`].filter(Boolean).join(", ");
    }
    if (domain === "logging") {
        // task-170 / F-11：折叠态摘要不许转储裸 key:value（原先唯一可见内容就是 "level: INFO"）。
        const level = entries["logLevel"] || entries["levelAgent"];
        return level ? t("settings.logSummary", { level: levelLabel(level) }) : "";
    }
    if (domain === "agent-profile") {
        return entries["userName"] || "";
    }
    if (domain === "user-preference") {
        // task-169 / F-10：折叠态摘要行（原先用户偏好折叠后只剩域名 + 远距箭头）。
        // theme 是 CP config 值；language 取自 settings store（D-899 唯一状态机，不在 CP 里）。
        const THEME_LABEL_KEY: Record<string, string> = {
            light: "settings.light",
            dark: "settings.dark",
            system: "settings.system",
        };
        const theme = entries["theme"],
            themeLabel = theme && THEME_LABEL_KEY[theme] ? t(THEME_LABEL_KEY[theme]) : "";
        return [themeLabel, t(LANGUAGE_LABEL_KEY[settings.language])].filter(Boolean).join(" · ");
    }
    return "";
}

/**
 * task-285：把「逐字段草稿」合回 CP 认的两个键（`defaults` / `models` 的 JSON 文本）。
 *
 * <p>三条判据的落点：
 * ② **往返字节不变** —— 深度相等时 `composeDefaults` 返回 `null`，这里就不往 payload 里放该键
 *   （`handleSave` 对空 payload 直接跳过 PUT）。真正改动过才重排版。
 * ④ **未登记键不丢** —— 重组以**原始对象**为底，只覆盖/删除本表单认识的键。
 *</p>
 *
 * <p>为什么「不在 body 里的叶子 = 取消该键」是安全的：`ConfigDomainPanel.handleSave` 只过滤
 * 「空值 / 锁定 / 不可写 / 实例专属落到下层」四种；而 model-config 的 CP meta 键是 `defaults`
 * 与 `models` 两个整键，**不存在** `defaults.<leaf>` 级别的锁定或不可写，所以叶子缺席只可能是
 * 「本来就没设 / 用户清空了」，两种都该等于删键。</p>
 */
function composeContextPolicyPayload(body: Record<string, string>): Record<string, string> {
    const entries = configStore.layerConfig[props.layer][CONTEXT_POLICY_DOMAIN] || {};
    const out: Record<string, string> = {};
    if (MODELS_KEY in body) out[MODELS_KEY] = body[MODELS_KEY];
    const drafts: Record<string, string> = {};
    for (const [key, value] of Object.entries(body)) {
        if (key.startsWith(DEFAULTS_PREFIX)) drafts[key.slice(DEFAULTS_PREFIX.length)] = value;
    }
    // 保存来自 models 子表时不要顺手重写 defaults（那会把「没动过」变成「动过」）。
    const defaultsTouched = !(MODELS_KEY in body) || Object.keys(drafts).length > 0;
    if (defaultsTouched) {
        for (const leaf of defaultsLeaves()) if (!(leaf.key in drafts)) drafts[leaf.key] = "";
        const text = composeDefaults(entries[DEFAULTS_KEY], drafts);
        if (text !== null) out[DEFAULTS_KEY] = text;
    }
    return out;
}

function validateJsonFields(domain: string, body: Record<string, string>): string | null {
    for (const field of domainSchemas.value[domain] ?? []) {
        if (field.type !== "json") continue;
        const value = body[field.key];
        if (!value) continue;
        try {
            JSON.parse(value);
        } catch {
            return `${field.label}: ${t("settings.invalidJson")}`;
        }
    }
    return null;
}

/**
 * API 请求模板面板的写入口（注入为 `submit`）：await 到真实 PUT 200 才 resolve，
 * 失败必须抛出——反馈（toast/内联错误）由面板自己给，所以本函数对
 * `model-config` 域不弹 toast，也不吞异常。
 */
async function submitTemplates(entries: Record<string, string>) {
    await handleSave("model-config", entries, true);
}

/**
 * @param quiet 专用面板自己给反馈时置 true（模板/智能体模板面板）；通用表单照旧由这里 toast。
 *   task-1411 并域后 `model-config` / `agent-config` 同时承载「专用面板 + 通用表单」，
 *   不能再用「按域白名单」判断谁负责反馈 —— 那会让通用表单的保存静默无反馈。
 */
async function handleSave(domain: string, body: Record<string, string>, quiet = false) {
    const panelOwnsFeedback = quiet;
    const jsonError = validateJsonFields(domain, body);
    if (jsonError) {
        if (panelOwnsFeedback) throw new Error(jsonError);
        toast.error(jsonError);
        return;
    }
    // task-125（D-899，方案 B）：user-preference.language 走 setLanguage（PLAN-0602 唯一
    // 状态机），从 CP payload 剥离 —— 双写必然漂移（启动只读 localStorage，CP 值是死水）。
    let payload = body;
    if (domain === CONTEXT_POLICY_DOMAIN) payload = composeContextPolicyPayload(body);
    if (domain === "user-preference" && "language" in body) {
        const { language, ...rest } = body;
        if (language) settings.setLanguage(language as Language);
        payload = rest;
    }
    savingDomains.value[domain] = true;
    try {
        // task-285：`model-config` 的逐字段表单在「什么都没改」时 payload 会是空对象
        // （`composeDefaults` 深度相等就返回 null ⇒ 不放 defaults；models 子表 unchanged 直接不 emit）。
        // 这种情况必须**静默返回**：既不发空 PUT（有清库语义风险），也不报「已保存」——
        // 报成功而实际一个请求都没发，就是把「跳过」伪装成「通过」。
        if (Object.keys(payload).length === 0 && domain !== "user-preference") return;
        // 只剩 language 被剥离时可能为空 —— 空 PUT 有清库语义风险，跳过（语言已成功应用）。
        if (Object.keys(payload).length > 0) {
            await configStore.putLayerConfig(
                props.layer,
                domain,
                payload,
                props.layer === "workspace" ? { workspaceId: props.workspaceId } : {},
            );
        }
        serverErrorsByDomain.value = { ...serverErrorsByDomain.value, [domain]: {} };
        await reloadLayer();
        if (!panelOwnsFeedback) {
            toast.success(`${domainLabel(domain)} ${t("common.saved")}`);
        }
    } catch (e) {
        // task-755：英文 detail 只进诊断日志，用户面走本地化文案 + 错误码。
        logger.warn("Failed to save config layer", e);
        const message = e instanceof Error ? e.message : String(e);
        const mapped: Record<string, string> = {};
        for (const key of Object.keys(payload)) if (message.includes(key)) mapped[key] = message;
        serverErrorsByDomain.value = { ...serverErrorsByDomain.value, [domain]: mapped };
        if (!panelOwnsFeedback) {
            toast.error(causeErrorToastText(t, e, `${t("settings.saveFailed")} ${domain}`));
        }
        if (panelOwnsFeedback) throw e;
    } finally {
        savingDomains.value[domain] = false;
    }
}

async function handleReset(domain: string, key: string) {
    try {
        // task-125：language 的重置 = 回默认语言（走同一状态机），不写 CP。
        if (domain === "user-preference" && key === "language") {
            settings.setLanguage(DEFAULT_LOCALE);
            await reloadLayer();
            toast.success(`${key} ${t("common.reset")}`);
            return;
        }
        // task-285：`defaults.<leaf>` 不是服务端的独立行，「重置」只能整键重写 —— 把该键从
        // `defaults` 对象里去掉后写回；去掉后对象为空且是实例层 ⇒ 直接删掉 `defaults` 整行，
        // 恢复「整域继承」，而不是把一个空对象钉在实例层。
        if (domain === CONTEXT_POLICY_DOMAIN && key.startsWith(DEFAULTS_PREFIX)) {
            const leaf = key.slice(DEFAULTS_PREFIX.length);
            const entries = configStore.layerConfig[props.layer][domain] || {};
            const obj = parseObjectValue(entries[DEFAULTS_KEY]);
            const drafts: Record<string, string> = {};
            for (const field of defaultsLeaves()) {
                drafts[field.key] = field.key === leaf ? "" : valueToText(obj[field.key]);
            }
            const text = composeDefaults(entries[DEFAULTS_KEY], drafts);
            if (text !== null) {
                const empty = Object.keys(parseObjectValue(text)).length === 0;
                if (props.layer === "instance" && empty) {
                    await configStore.deleteInstanceKey(domain, DEFAULTS_KEY);
                } else {
                    await configStore.putLayerConfig(
                        props.layer,
                        domain,
                        { [DEFAULTS_KEY]: text },
                        props.layer === "workspace" ? { workspaceId: props.workspaceId } : {},
                    );
                }
            }
            await reloadLayer();
            toast.success(`${key} ${t("common.reset")}`);
            return;
        }
        if (props.layer === "instance") {
            await configStore.deleteInstanceKey(domain, key);
        } else {
            await configStore.putLayerConfig(
                props.layer,
                domain,
                { [key]: "" },
                props.layer === "workspace" ? { workspaceId: props.workspaceId } : {},
            );
        }
        await reloadLayer();
        toast.success(`${key} ${t("common.reset")}`);
    } catch (e) {
        logger.warn("Failed to reset config key", e);
        // task-846：重置失败不再借用「保存失败」文案（P1-1 同类语义错位），错误码照常附上。
        toast.error(causeErrorToastText(t, e, t("settings.resetFailed")));
    }
}
</script>

<template>
    <!-- task-227：外层 `div` 只为**页内锚点**服务（`#settings-domain-<域>`），组页的分段导航
         直接跳到这一段；单域页也带同一个 id，所以同一套锚点两处都成立。`scroll-mt-14` 让跳转后
         段落不被粘性页头顶掉。 -->
    <div
        v-for="domain in visibleDomains"
        :key="domain"
        :id="'settings-domain-' + domain"
        class="scroll-mt-14"
    >
        <!-- PLAN-0523 T3.1: model-config 合并为「模型提供方」分区；旧 ProfilePanel 已退役。 -->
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
            <ContextTemplatesPanel
                :key="layer + '-templates'"
                class="mb-2"
                :entries="templatesEntriesFor(domain)"
                :saving="savingDomains[domain] || false"
                :layer="layer"
                :readonly="readonly"
                :submit="submitTemplates"
                @save="handleSave(domain, $event, true)"
                @dirty="onPanelDirty(domain, $event)"
            />
        </template>
        <template v-else-if="domain === 'agent-config'">
            <AgentTemplatesPanel
                class="p-4"
                :entries="configStore.layerConfig[layer][domain] || {}"
                :saving="savingDomains[domain] || false"
                :readonly="readonly"
                @save="handleSave(domain, $event, true)"
                @dirty="onPanelDirty(domain, $event)"
            />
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
        <!-- PLAN-0764 T1.5：实例层同样走专用面板（profile 单元）；旧通用表单的 model/dimensions
             两键不在 CP schema 里（validateEmbeddingLayer 只收 profile），是必 400 的错配。
             D-1122 / T2.4：**工作区层不渲染这一块** —— 那里的 PUT 必得 400（域已退出工作区层），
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
        <!-- D-1122 / T2.4 第二道保险：embedding 落到**非写层**（workspace / workspace-default）时
             整块不渲染 —— 既不挂 EmbeddingSettingsPanel，也**不许落回**下面的通用
             ConfigDomainPanel（那会画出 CP 必 400 的 model/dimensions 两键，正是 PLAN-0764 修掉的错配）。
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
