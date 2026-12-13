/**
 * 「层 × 域」配置面板的**字段 schema 表**：域 → 控件清单。
 *
 * <p>从 `ConfigLayerPanels.vue` 抽出：这里是数据密集区（10 个域的字段定义 + 三套标签映射），
 * 组件本体只负责渲染与保存。schema 仍然按 `t()` **调用时**求值（切语言后重算），
 * 所以这里导出的是工厂而不是常量表。</p>
 */
import type { DomainField } from "./ConfigDomainPanel.vue";
import { SUPPORTED_LOCALES } from "../../i18n/locale";
import type { Language } from "../../types";
import { DEFAULTS_PREFIX, defaultsLeaves } from "./contextPolicyForm";

/** schema 行可能带 `max`（渲染侧目前不消费，但保留原有运行时形状）。 */
export type SchemaField = DomainField & { max?: number };

/** `t()` 的最小形状；调用方传 `useI18n()` 的 `t`，保持响应式。 */
export type Translate = (key: string, named?: Record<string, unknown>) => string;

/** 语言显示名只有 id → i18n key 映射；清单本体永远是 SUPPORTED_LOCALES。 */
export const LANGUAGE_LABEL_KEY: Record<Language, string> = {
    "zh-Hans": "settings.languageZh",
    en: "settings.languageEn",
};

/** 日志级别是 CP 值（INFO/...），正文给中文名，值仍用原文。 */
export const LOG_LEVEL_LABEL_KEY: Record<string, string> = {
    TRACE: "settings.logLevelTrace",
    DEBUG: "settings.logLevelDebug",
    INFO: "settings.logLevelInfo",
    WARN: "settings.logLevelWarn",
    ERROR: "settings.logLevelError",
};

export function levelLabel(t: Translate, level: string): string {
    // CP 的 enum 同时允许大写与小写（logging.json: INFO/info），词表按大写键归一。
    const key = LOG_LEVEL_LABEL_KEY[level.toUpperCase()];
    return key ? t(key) : level;
}

export function levelOptions(t: Translate): Array<{ label: string; value: string }> {
    return ["TRACE", "DEBUG", "INFO", "WARN", "ERROR"].map((level) => ({
        label: levelLabel(t, level),
        value: level,
    }));
}

/**
 * 布尔枚举人话化。旧标签直接写 wire 值 `true` / `false`，与来源短语拼起来会变成
 * 「true（代码默认）」——用户读不懂；改成「开启 / 关闭」后同一处渲染为「开启（代码默认）」。
 * 值（value）仍是 CP 的 wire 值，展示层单独改词不影响读写语义。
 */
export function boolOptions(t: Translate): { label: string; value: string }[] {
    return [
        { label: t("settings.boolValueTrue"), value: "true" },
        { label: t("settings.boolValueFalse"), value: "false" },
    ];
}

/**
 * `model-config` 的控件按 catalog 的 typed 叶子生成，**不再手写两个 JSON 框**。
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

function ctxPolicySummaryProviderLabel(t: Translate, value: string): string {
    return value === "llm"
        ? t("settings.ctxSummaryProviderLlm")
        : t("settings.ctxSummaryProviderRule");
}

function ctxPolicyFields(t: Translate): SchemaField[] {
    return defaultsLeaves().map((leaf) => {
        const label = t(`settings.ctx.${leaf.key}`);
        const key = DEFAULTS_PREFIX + leaf.key;
        if (leaf.type === "boolean") return { key, label, type: "select", options: boolOptions(t) };
        if (leaf.type === "enum") {
            return {
                key,
                label,
                type: "select",
                options: (leaf.enumValues ?? []).map((option) => ({
                    label: ctxPolicySummaryProviderLabel(t, option.value),
                    value: option.value,
                })),
            };
        }
        if (leaf.type === "integer" || leaf.type === "number") {
            const max = CTX_POLICY_MAX[leaf.key];
            // 布尔字段这里用 select + boolOptions：本文件既有布尔键（useRegistry / useSupervisor /
            // providerRequestFingerprintEnabled）都是这个形态，保持一致；不新引入 Switch 控件类型
            // 是为了不碰 ConfigDomainPanel 的渲染分支。
            return max === undefined
                ? { key, label, type: "number" }
                : { key, label, type: "number", max };
        }
        return { key, label, type: "text" };
    });
}

/** 域 → 控件清单。每次 locale 变化都会重新求值，文案跟随语言。 */
export function buildDomainSchemas(t: Translate): Record<string, SchemaField[]> {
    return {
        // `model-config` 是 llm-provider + context-policy + api-request-templates 的合并域。
        //  (决策 #13)：profile / 每模型 modelParams 由「模型提供方」分区（ProviderHub）就地编辑，
        // 所以这里只给 **context-policy 那一半**的字段。
        // `defaults` 的 13 个类型化键逐个给控件；`models` 是按模型覆盖子表，
        // 由下方 <ModelConfigOverridesSection> 渲染（**不在这里出现**，所以本域没有 json 字段了）。
        "model-config": ctxPolicyFields(t),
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
            {
                key: "defaultTimeoutSecs",
                label: t("settings.fieldDefaultTimeoutSecs"),
                type: "number",
            },
            { key: "maxTimeoutSecs", label: t("settings.fieldMaxTimeoutSecs"), type: "number" },
        ],
        "provider-egress": [
            {
                key: "allowedHosts",
                label: t("settings.fieldProviderEgressAllowedHosts"),
                type: "textarea",
            },
            {
                key: "allowLoopback",
                label: t("settings.fieldProviderEgressAllowLoopback"),
                type: "select",
                options: boolOptions(t),
            },
            {
                key: "allowPrivate",
                label: t("settings.fieldProviderEgressAllowPrivate"),
                type: "select",
                options: boolOptions(t),
            },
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
                options: boolOptions(t),
            },
            {
                key: "useSupervisor",
                label: t("settings.fieldUseSupervisor"),
                type: "select",
                options: boolOptions(t),
            },
            //  B-1: provider-layer request fingerprint switch (workspace-writable,
            // default true); independent from the context-fingerprint key.
            {
                key: "providerRequestFingerprintEnabled",
                label: t("settings.fieldProviderRequestFingerprint"),
                type: "select",
                options: boolOptions(t),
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
            {
                key: "toolOutputLimitBytes",
                label: t("settings.fieldToolOutputLimit"),
                type: "number",
            },
            // ChatRun 累计预算（值键 user/workspace 可写；*Ceiling 仅 instance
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
            // 语义重复/无进展检测阈值与窗口（值键 user/workspace 可写；
            // escalate/window 的 *Ceiling 仅 instance 层可写，0 = 不钳制）。
            { key: "loopRepeatWarn", label: t("settings.fieldLoopRepeatWarn"), type: "number" },
            {
                key: "loopRepeatRefuse",
                label: t("settings.fieldLoopRepeatRefuse"),
                type: "number",
            },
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
                // 选项由 SSOT 派生，不写死两条；与 theme 同为 select（既有惯例）。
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
                options: levelOptions(t),
            },
            {
                key: "levelAgent",
                label: t("settings.fieldLevelAgent"),
                type: "select",
                options: levelOptions(t),
            },
            {
                key: "levelCp",
                label: t("settings.fieldLevelCp"),
                type: "select",
                options: levelOptions(t),
            },
            {
                key: "levelRuntime",
                label: t("settings.fieldLevelRuntime"),
                type: "select",
                options: levelOptions(t),
            },
            {
                key: "levelUi",
                label: t("settings.fieldLevelUi"),
                type: "select",
                options: levelOptions(t),
            },
            {
                key: "centralTelemetryEnabled",
                label: t("settings.fieldCentralTelemetryEnabled"),
                type: "select",
                options: boolOptions(t),
            },
        ],
    };
}
