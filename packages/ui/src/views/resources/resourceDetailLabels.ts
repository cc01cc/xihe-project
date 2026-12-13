import type { ResourceLayer } from "../../lib/settingsIa";
import type { BooleanLabels } from "./detailFields";

type Translate = (key: string) => string;
type TranslateExists = (key: string) => boolean;

/** 层名文案：优先取该资源自己的 `layerTab` 键，缺键再回落通用层文案。 */
export function layerLabel(
    t: Translate,
    te: TranslateExists,
    target: { resourceId: string | null; value: ResourceLayer },
): string {
    const { resourceId, value } = target;
    const key = `resources.layerTab.${resourceId ?? "credentials"}.${value}`;
    // `te()` 判存在而不是"t() 返回的是否等于键"：后者在真 vue-i18n 下会先打一条
    // "Not found … key" 警告再回落，日志里的噪声会让人以为缺键。
    if (te(key)) return t(key);
    const generic: Record<ResourceLayer, string> = {
        USER: "resources.layerUser",
        WORKSPACE: "resources.layerWorkspace",
        INSTANCE: "resources.layerInstance",
    };
    return t(generic[value]);
}

/** 后端上报的层名（instance / workspace / user）→ 本地化层名；未知值原样返回。 */
export function scopeLabel(t: Translate, value: unknown): unknown {
    if (typeof value !== "string") return value;
    switch (value.toLowerCase()) {
        case "instance":
            return t("resources.layerInstance");
        case "workspace":
            return t("resources.layerWorkspace");
        case "user":
            return t("resources.layerUser");
        default:
            return value;
    }
}

/** 布尔值文案（下传给 `collectFields`，字段装配本身在 `detailFields.ts`）。 */
export function booleanLabels(t: Translate): BooleanLabels {
    return {
        true: t("resources.detail.boolean.true"),
        false: t("resources.detail.boolean.false"),
    };
}

/** 字段行的 testid：取文案键末段（`resources.detail.fields.fingerprint` ⇒ `fingerprint`）。 */
export function fieldTestId(labelKey: string): string {
    return `resource-detail-field-${labelKey.split(".").slice(-1)[0]}`;
}

export function isoTime(ms: number): string {
    return new Date(ms).toISOString();
}

export function findOrNull<T>(rows: readonly T[], predicate: (row: T) => boolean): T | null {
    return rows.find((row) => predicate(row)) ?? null;
}
