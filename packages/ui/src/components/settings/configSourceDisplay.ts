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
export function sourceDisplayFor(
    meta: Record<string, ConfigKeyMeta> | undefined,
    key: string,
    layer: ConfigLayer | undefined,
    t: Translate,
): { badge: string; hint: string; showBadge: boolean } {
    const item = meta?.[key];
    if (!item) return { badge: "", hint: "", showBadge: false };
    const badge = sourceTextForKey(meta, key, t);
    if (item.locked) return { badge, hint: t("settings.configSourceEnv"), showBadge: true };
    if (item.adminLocked) {
        return {
            badge,
            hint: t("settings.adminLockReason", { reason: item.lockReason ?? "" }),
            showBadge: true,
        };
    }
    if (layer === "instance") {
        return {
            badge,
            hint: item.overridable
                ? t("settings.configSourceOverridable")
                : t("settings.configSourceInstanceOnly"),
            showBadge: true,
        };
    }
    if (item.source === "none") {
        return { badge, hint: t("settings.configSourceNone"), showBadge: true };
    }
    if (layer && item.source !== layer) {
        return {
            badge: sourceTextForKey(meta, key, t, "badge"),
            hint: t("settings.configSourceInherited", {
                source: sourceTextForKey(meta, key, t),
            }),
            showBadge: true,
        };
    }
    if (!item.writable) return { badge, hint: t("settings.configSourceReadonly"), showBadge: true };
    return { badge, hint: "", showBadge: true };
}
