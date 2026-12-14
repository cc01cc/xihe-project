/**
 * 配置面板的**纯派生**：生效值展平、context-policy 载荷合成、JSON 字段校验、折叠态摘要。
 *
 * <p>从 `ConfigLayerPanels.vue` 抽出。这里全部是「给定读面数据 → 给定结果」的纯函数，
 * 不持有 store/ref：组件把 `layerConfig` 的当前值传进来，返回值仍是同一套判据，
 * 只是不再和渲染逻辑写在一个文件里。</p>
 */
import type { DomainField } from "./ConfigDomainPanel.vue";
import {
    CONTEXT_POLICY_DOMAIN,
    DEFAULTS_KEY,
    DEFAULTS_PREFIX,
    MODELS_KEY,
    composeDefaults,
    decomposeDefaults,
    defaultsLeaves,
} from "./contextPolicyForm";
import { parseLlmProfileValue } from "../../services/llmProviderProfile";
import type { RuntimeTranslate } from "../../i18n/useT";
import { LANGUAGE_LABEL_KEY, levelLabel } from "./configLayerPanelSchemas";

/** 生效值展平的落点：`undefined` = 尚未拿到（组件据此维持旧渲染）。 */
export function flattenEffective(
    domain: string,
    raw: Record<string, string>,
): Record<string, string> {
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

/**
 * 把「逐字段草稿」合回 CP 认的两个键（`defaults` / `models` 的 JSON 文本）。
 *
 * <p>三条判据的落点：
 * ② **往返字节不变** —— 深度相等时 `composeDefaults` 返回 `null`，这里就不往 payload 里放该键
 *  （`handleSave` 对空 payload 直接跳过 PUT）。真正改动过才重排版。
 * ④ **未登记键不丢** —— 重组以**原始对象**为底，只覆盖/删除本表单认识的键。
 * </p>
 *
 * <p>为什么「不在 body 里的叶子 = 取消该键」是安全的：`ConfigDomainPanel.handleSave` 只过滤
 * 「空值 / 锁定 / 不可写 / 实例专属落到下层」四种；而 model-config 的 CP meta 键是 `defaults`
 * 与 `models` 两个整键，**不存在** `defaults.<leaf>` 级别的锁定或不可写，所以叶子缺席只可能是
 * 「本来就没设 / 用户清空了」，两种都该等于删键。</p>
 */
export function composeContextPolicyPayload(
    entries: Record<string, string>,
    body: Record<string, string>,
): Record<string, string> {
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

export function validateJsonFields(
    schema: readonly DomainField[] | undefined,
    body: Record<string, string>,
    t: RuntimeTranslate,
): string | null {
    for (const field of schema ?? []) {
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

export interface SummaryInput {
    domain: string;
    entries: Record<string, string>;
    /** settings store 的当前语言（user-preference 的摘要要它）。 */
    language: keyof typeof LANGUAGE_LABEL_KEY;
    providerDisplayName: (providerId: string) => string;
    t: RuntimeTranslate;
}

/** 折叠态摘要行：空串表示「没有可摘要的内容」。 */
export function summarizeDomain(input: SummaryInput): string {
    const { domain, entries, language, providerDisplayName, t } = input;
    if (Object.keys(entries).length === 0) return "";
    if (domain === "model-config") {
        // summarize the resolved profile unit (profile + per-model overrides).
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
        // 折叠态摘要不许转储裸 key:value（原先唯一可见内容就是 "level: INFO"）。
        const level = entries["logLevel"] || entries["levelAgent"];
        return level ? t("settings.logSummary", { level: levelLabel(t, level) }) : "";
    }
    if (domain === "agent-profile") {
        return entries["userName"] || "";
    }
    if (domain === "user-preference") {
        // 折叠态摘要行（原先用户偏好折叠后只剩域名 + 远距箭头）。
        // theme 是 CP config 值；language 取自 settings store。
        const THEME_LABEL_KEY: Record<string, string> = {
            light: "settings.light",
            dark: "settings.dark",
            system: "settings.system",
        };
        const theme = entries["theme"],
            themeLabel = theme && THEME_LABEL_KEY[theme] ? t(THEME_LABEL_KEY[theme]) : "";
        return [themeLabel, t(LANGUAGE_LABEL_KEY[language])].filter(Boolean).join(" · ");
    }
    return "";
}
