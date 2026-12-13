/**
 * 组织成员的查询键与取数函数（唯一出处）。
 *
 * <p>查询键集中在这里，是因为「谁失效谁」必须只有一种说法：读侧用
 * `orgUnitQueryKeys.choices()` 取数，写侧 `invalidateQueries({ queryKey: orgUnitQueryKeys.all })`
 * 一次失效全部组织单元读面。键写散在组件里，迟早出现「改了 A 忘了失效 B」。</p>
 */
import { api } from "../../composables/api";

/** 移动/批量写面板里可选的组织单元（带层级，用于缩进显示）。 */
export interface OrgUnitChoice {
    id: string;
    name: string;
    depth: number;
}

export const orgUnitQueryKeys = {
    all: ["orgUnits"] as const,
    /** 扁平化的全量单元清单。 */
    choices: () => [...orgUnitQueryKeys.all, "choices"] as const,
};

/**
 * 逐层 BFS 拉全量单元。
 *
 * <p>契约没有「一次拿整棵树」的端点（`GET /org-units` 只按 `parentId` 列一层），所以这条
 * N+1 遍历只能留在取数函数里；缓存的职责交给 Vue Query —— 面板开关不再重走一遍树。</p>
 */
export async function fetchOrgUnitChoices(): Promise<OrgUnitChoice[]> {
    const choices: OrgUnitChoice[] = [];
    const queue: Array<{ id: string | null; depth: number }> = [{ id: null, depth: 0 }];
    const seen = new Set<string>();
    while (queue.length) {
        const cursor = queue.shift();
        if (!cursor) break;
        const nodes = await api.listOrgUnits(cursor.id ? { parentId: cursor.id } : {});
        for (const node of nodes) {
            if (seen.has(node.id)) continue;
            seen.add(node.id);
            choices.push({ id: node.id, name: node.name, depth: cursor.depth });
            if (node.hasChildren) queue.push({ id: node.id, depth: cursor.depth + 1 });
        }
    }
    return choices;
}
