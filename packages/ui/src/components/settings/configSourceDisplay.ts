/**
 * 配置来源词表与唯一来源判定（从 ConfigDomainPanel.vue 抽出，task-1405）。
 *
 * `layer` = 层名（生效层徽标、`sourceText()` 既有语义）；`badge` = 继承行的**来源类型短语**
 * （对齐 PLAN-0554 design.md:110 词表：`instance 默认` / `workspace 覆盖` / `user 覆盖` / `code default`；
 *  `workspace-default` 词表无对应短语，按"工作区默认"短语化。`env` / `none` 两面同文但**继承分支不可达**
 *  （`locked` 与 `source==="none"` 都在继承分支之前返回）。
 */
import type { ConfigKeyMeta, ConfigLayer } from "../../stores/config";

type Translate = (key: string, named?: Record<string, unknown>) => string;

export const SOURCE_LABELS: Record<string, { layer: string; badge: string }> = {
    env: { layer: "settings.configSourceEnv", badge: "settings.configSourceEnv" },
    workspace: {
        layer: "settings.configSourceWorkspace",
        badge: "settings.configSourceWorkspaceOverride",
    },
    "workspace-default": {
        layer: "settings.configSourceWorkspaceDefault",
        badge: "settings.configSourceWorkspaceDefaultBadge",
    },
    user: { layer: "settings.configSourceUser", badge: "settings.configSourceUserOverride" },
    instance: {
        layer: "settings.configSourceInstance",
        badge: "settings.configSourceInstanceDefault",
    },
    code: { layer: "settings.configSourceCode", badge: "settings.configSourceCodeDefault" },
    none: { layer: "settings.configSourceNone", badge: "settings.configSourceNone" },
};

/** 来源文案；`face` 选「层名」还是「来源类型短语」—— 同一张词表，没有第二份 switch。 */
// oxlint-disable-next-line eslint/max-params -- 既有四参签名，三个调用点不值得为计数拆对象
export function sourceTextForKey(
    meta: Record<string, ConfigKeyMeta> | undefined,
    key: string,
    t: Translate,
    face: "layer" | "badge" = "layer",
): string {
    const source = meta?.[key]?.source;
    const labels = source ? SOURCE_LABELS[source] : undefined;
    return labels ? t(labels[face]) : "";
}

/**
 * task-251 / D-1046：**唯一的来源判定** —— 这一行的 badge 文案、说明文案、以及要不要显示 badge。
 *
 * 继承行（design.md:105 要求 badge + 继承说明**并存**）：
 *   badge = 来源类型短语（实例默认 / 工作区覆盖 / 代码默认），
 *   hint  = 「继承自 <具体层名>」（task-1444：用户裁定不再泛称「上层」）。
 * 自有层 / 锁定 / env / 只读行的文案一字不动。
 */
// oxlint-disable-next-line eslint/max-params -- 与 sourceTextForKey 同源的四参签名
export function sourceDisplayFor(
    meta: Record<string, ConfigKeyMeta> | undefined,
    key: string,
    layer: ConfigLayer | undefined,
    t: Translate,
): { badge: string; hint: string; showBadge: boolean } {
    const item = meta?.[key];
    if (!item) return { badge: "", hint: "", showBadge: false };
    const badge = sourceTextForKey(meta, key, t);
    const layerName = (): string => sourceTextForKey(meta, key, t);
    if (item.locked) return { badge, hint: t("settings.configSourceEnv"), showBadge: true };
    if (item.adminLocked) {
        return {
            badge,
            hint: t("settings.adminLockReason", { reason: item.lockReason ?? "" }),
            showBadge: true,
        };
    }
    if (item.source === "none") {
        return { badge: t("settings.configSourceNone"), hint: "", showBadge: true };
    }
    /*
     * task-1453：行内三态必须自解释 —— `本层` / `继承自 <具体层>` / `默认值`。
     * 旧实现把「继承自 <层>」只放进 hint，badge 仍是来源类型短语（实例默认/代码默认），
     * 实例层更整段短路成「可被覆盖」，读者要跨两处拼句子才知道值从哪来。
     */
    if (item.source === "code") {
        return {
            badge: t("settings.configSourceCode"),
            hint: item.overridable ? t("settings.configSourceOverridable") : "",
            showBadge: true,
        };
    }
    if (layer && item.source === layer) {
        return {
            badge: t("settings.configSourceThisLayer"),
            hint: item.overridable
                ? t("settings.configSourceOverridable")
                : layer === "instance"
                  ? t("settings.configSourceInstanceOnly")
                  : "",
            showBadge: true,
        };
    }
    if (layer && item.source) {
        return {
            badge: t("settings.configSourceInherited", { source: layerName() }),
            hint: item.overridable ? t("settings.configSourceOverridable") : "",
            showBadge: true,
        };
    }
    if (!item.writable) return { badge, hint: t("settings.configSourceReadonly"), showBadge: true };
    return { badge, hint: "", showBadge: true };
}

/**
 * task-1453：字段键与 CP meta 键不同构 —— `model-config` 的 13 个上下文叶子是
 * `defaults.<leaf>`，而 meta 只给整键 `defaults`。找不到精确键时回落父键，
 * 否则行内来源永远不渲染（「徽标已有、行内读不出来」的根因）。
 */
export function sourceMetaKey(
    meta: Record<string, ConfigKeyMeta> | undefined,
    fieldKey: string,
): string | undefined {
    if (meta?.[fieldKey]) return fieldKey;
    if (fieldKey.startsWith("defaults.") && meta?.defaults) return "defaults";
    return undefined;
}

/**
 * task-1523: the declared range CP enforces, rendered from `meta[].bounds` — **never** from
 * `DomainField.max` and never from a hard-coded constant (task-1523a deleted the front-end
 * `numberRule` for exactly that reason). Returns "" when the row declares no bound, so the
 * caller renders nothing rather than inventing one.
 *
 * A whole-unit row (`model-config.defaults`) carries one bound per nested declaration, so the
 * field key (`defaults.softThresholdPct`) is matched against `leaf`, not the row key. A
 * one-sided declaration renders one side only; a null/blank `unit` adds no unit suffix.
 */
export function boundsTextFor(
    meta: Record<string, ConfigKeyMeta> | undefined,
    fieldKey: string,
): string {
    const metaKey = sourceMetaKey(meta, fieldKey);
    if (!metaKey) return "";
    const bounds = meta?.[metaKey]?.bounds ?? [];
    const hit = bounds.find((entry) => entry.leaf === fieldKey);
    if (!hit) return "";
    const min = hit.min ?? null;
    const max = hit.max ?? null;
    if (min === null && max === null) return "";
    const unit = typeof hit.unit === "string" && hit.unit.trim() ? ` ${hit.unit.trim()}` : "";
    if (min !== null && max !== null) return `${min}–${max}${unit}`;
    if (max !== null) return `≤ ${max}${unit}`;
    return `≥ ${min}${unit}`;
}

/** 行内三态入口：父键下无生效值的叶子单独标「未设置」，其余交给 `sourceDisplayFor`。 */
// oxlint-disable-next-line eslint/max-params -- 调用点只有一个，拆对象只增加噪音
export function sourceDisplayForField(
    meta: Record<string, ConfigKeyMeta> | undefined,
    fieldKey: string,
    layer: ConfigLayer | undefined,
    t: Translate,
    hasEffectiveValue: boolean,
): { badge: string; hint: string; showBadge: boolean; range: string } {
    const key = sourceMetaKey(meta, fieldKey);
    const range = boundsTextFor(meta, fieldKey);
    if (!key) return { badge: "", hint: "", showBadge: false, range };
    if (key !== fieldKey && !hasEffectiveValue) {
        return { badge: t("settings.configSourceNone"), hint: "", showBadge: true, range };
    }
    return { ...sourceDisplayFor(meta, key, layer, t), range };
}
