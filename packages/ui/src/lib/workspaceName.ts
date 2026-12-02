import { shortId } from "./shortId";

/**
 * 当前工作区的显示名（task-1753）：有名字用名字，缺名回退**短 id**。
 *
 * <p>面包屑与工作区分组头共用这一份投影；不印泛称「工作区」或 `Workspace`，
 * 因为两个缺名工作区会因此不可区分。短 id 是仓内唯一的对外截断口径。</p>
 */
export function workspaceDisplayName(id: string | null | undefined, name?: string | null): string {
    const named = (name ?? "").trim();
    if (named) return named;
    return shortId(id);
}
