import { shortId } from "./shortId";

/**
 * 首装种子工作区的默认名（CP `FirstRunContentSeeder.WORKSPACE_NAME`）。
 *
 * UI 只在**展示**时把它映射成本地化的「默认工作区」，不回写数据库，
 * 也不改 CP 种子；用户改过名后按真实名称展示。
 */
export const SEEDED_DEFAULT_WORKSPACE_NAME = "Default workspace";

/**
 * 当前工作区的显示名（task-1753）：有名字用名字，缺名回退**短 id**。
 *
 * <p>面包屑与工作区分组头共用这一份投影；不印泛称「工作区」或 `Workspace`，
 * 因为两个缺名工作区会因此不可区分。短 id 是仓内唯一的对外截断口径。</p>
 *
 * <p>种子默认名需要本地化展示：调用方传 `defaultLabel`（通常是
 * `t("workspace.defaultName")`）时，`Default workspace` 显示为「默认工作区」；
 * 未传时保持原值，供非 UI 场景复用。</p>
 */
export function workspaceDisplayName(
    id: string | null | undefined,
    name?: string | null,
    defaultLabel?: string,
): string {
    const named = (name ?? "").trim();
    if (named === SEEDED_DEFAULT_WORKSPACE_NAME && defaultLabel) return defaultLabel;
    if (named) return named;
    return shortId(id);
}
