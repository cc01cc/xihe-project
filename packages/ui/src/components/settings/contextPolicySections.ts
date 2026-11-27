/**
 * task-1405 C3：`context-policy` 的 13 个叶子按「阈值与压缩 / 读取与窗口上限 / 摘要生成」分组。
 *
 * <p>分组只按 key 形状切片，字段清单仍来自 schema（CP 增删叶子时自动跟随）；未登记的新叶子
 * 落在第一组，保证不会因为分类缺失而静默消失。</p>
 */
import type { DomainField } from "./ConfigDomainPanel.vue";

export interface ContextPolicySection {
    id: string;
    labelKey: string;
    fields: DomainField[];
    openByDefault: boolean;
}

const LIMITS = new Set([
    "keepRecentMessages",
    "agentsMdMaxBytes",
    "envMaxBytes",
    "maxInputTokens",
    "pruneWindowChars",
]);
const SUMMARY = new Set(["summaryProvider", "summaryModel", "summaryTimeoutMs"]);

export function contextPolicySections(schema: DomainField[]): ContextPolicySection[] {
    const threshold: DomainField[] = [];
    const limits: DomainField[] = [];
    const summary: DomainField[] = [];
    for (const field of schema) {
        const leaf = field.key.startsWith("defaults.")
            ? field.key.slice("defaults.".length)
            : field.key;
        if (LIMITS.has(leaf)) limits.push(field);
        else if (SUMMARY.has(leaf)) summary.push(field);
        // 阈值与压缩组 = 其余键（含 fingerprintEnabled / 各阈值 / 未登记的新叶子）。
        else threshold.push(field);
    }
    return [
        {
            id: "threshold",
            labelKey: "settings.ctxGroupThreshold",
            fields: threshold,
            openByDefault: true,
        },
        {
            id: "limits",
            labelKey: "settings.ctxGroupLimits",
            fields: limits,
            openByDefault: true,
        },
        {
            id: "summary",
            labelKey: "settings.ctxGroupSummary",
            fields: summary,
            openByDefault: true,
        },
    ].filter((section) => section.fields.length > 0);
}
