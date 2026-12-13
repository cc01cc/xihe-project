import { ref } from "vue";
import type { QueryClient } from "@tanstack/vue-query";
import { ApiError, type ApiOrgUnitNode } from "../../../composables/api";
import { appQueryClient } from "../../../lib/queryClient";
import {
    fetchOrgUnitChildren,
    fetchOrgUnitRoots,
    orgUnitQueryKeys,
    searchOrgUnitTree,
} from "../orgMemberQueries";

/**
 * 组织单元树的状态机。与渲染（reka-ui Tree）分离 ——
 * 懒加载的判据是**请求计数**，只有状态机能被单测直接驱动，DOM 断言证明不了
 * 「首屏只发一个请求」。
 *
 * <p>懒加载语义（openapi.yaml listOrgUnits）：无参 = 可见树顶；`parentId` = 直接子级；
 * `hasChildren` 是「展开是否值得发请求」的唯一依据，UI 不猜。`q` 是**子树内**名搜
 * （服务端忽略 parentId），`search()` 是 UI 侧唯一发 `q` 的地方 —— 不许把 q 发成全局搜索。</p>
 */
export const ORG_TREE_EXPANDED_KEY = "xihe-org-tree-expanded";
/**
 * 首访默认展开的节点预算。首屏只展开「根 + 第 1 层」，超过预算时退回
 * 只展示根（不展开任何根），并把 `firstVisitLimited` 交给面板提示。
 *
 * <p>取 40 落在 30–50 的合理区间内；预算按**已加载节点**计（根自身 + 第 1 层子级），
 * 不是按请求数计。</p>
 */
export const ORG_TREE_FIRST_VISIT_NODE_LIMIT = 40;

/**
 * 已加载单元节点的 id → 名称注册表（模块级单例）。成员行的「所在单元」列从这里解析
 * （contract 的 member 视图只带 orgUnitId 不带单元名）；没加载过的单元**显示 id 本身**，
 * 不编造名字。整体替换 Map 而不是原地 set，保持模板读取的响应性。
 */
export const orgUnitNames = ref<Map<string, string>>(new Map());

/** 登记一个已知单元名（整体替换 Map 保持模板读取的响应性）。 */
function rememberUnitName(unit: Pick<ApiOrgUnitNode, "id" | "name">): void {
    if (orgUnitNames.value.get(unit.id) === unit.name) return;
    orgUnitNames.value = new Map(orgUnitNames.value).set(unit.id, unit.name);
}

/**
 * 子层取数：走查询缓存。
 *
 * <p>原先这里有一张模块级 `inflightChildren` 表，只为「树面板懒加载」与「成员表名字解析」
 * 同时要同一层时不发两份请求。现在请求去重、跨组件共享与写后失效都由查询键承担
 * （`orgUnitQueryKeys.children(parentId)`），那张表连同它的清理时机一起删掉 —— 两套去重
 * 并存只会让人不知道该信哪一套。</p>
 */
function fetchChildren(client: QueryClient, parentId: string): Promise<ApiOrgUnitNode[]> {
    return client.query({
        queryKey: orgUnitQueryKeys.children(parentId),
        queryFn: () => fetchOrgUnitChildren(parentId),
    });
}

/**
 * 把成员行引用的单元名补进注册表。
 *
 * <p>读面契约（openapi `OrgUnitMemberView`）只给 `orgUnitId`，不带单元名；而树是**懒加载**的，
 * 未展开的单元从来没进过 `orgUnitNames` ⇒ 「所在单元」列会退回 UUID。这里只在**确有缺失**时，
 * 从当前选中单元起按 `parentId` 一层层补齐（拿到的名字立即登记，找齐即停）；不动树面板状态，
 * 也不做全树预取。失败静默（调用方保留 em dash 兜底，绝不把 UUID 当名字显示）。</p>
 */
export async function resolveOrgUnitNames(
    root: Pick<ApiOrgUnitNode, "id" | "name" | "hasChildren">,
    ids: Iterable<string>,
    client: QueryClient = appQueryClient,
): Promise<void> {
    rememberUnitName(root);
    const missing = new Set<string>();
    for (const id of ids) {
        if (id && !orgUnitNames.value.has(id)) missing.add(id);
    }
    if (!missing.size) return;

    const queue: ApiOrgUnitNode[] = [];
    const visited = new Set<string>();
    /** 根只有 id/name/hasChildren；children 请求只需要 id。 */
    let cursor: { id: string; hasChildren: boolean } = root;
    while (cursor && missing.size) {
        if (!cursor.hasChildren) break;
        let children: ApiOrgUnitNode[];
        try {
            children = await fetchChildren(client, cursor.id);
        } catch {
            return;
        }
        for (const child of children) {
            rememberUnitName(child);
            missing.delete(child.id);
            if (child.hasChildren && !visited.has(child.id)) {
                visited.add(child.id);
                queue.push(child);
            }
        }
        const next = queue.shift();
        if (!next) break;
        cursor = next;
    }
}

/** 404 / 403 / 其它 —— 404 与 403 是两种语义，文案不许混（卡面 ⑤）。 */
export type OrgTreeErrorKind = "not-found" | "forbidden" | "other";

export interface OrgTreeItem {
    key: string;
    label: string;
    unit: ApiOrgUnitNode;
    children: OrgTreeItem[];
    /** 子节点已拉取（hasChildren=false 时恒 true，无需请求）。 */
    childrenLoaded: boolean;
    childrenLoading: boolean;
    childrenError: OrgTreeErrorKind | "";
}

/**
 * 契约（openapi.yaml listOrgUnits/listOrgUnitMembers，顺序承载语义）：
 * `404 ORG_UNIT_NOT_FOUND` = 非成员或单元不存在（**不许说成"没权限"** —— 非成员无权得知
 * 单元是否存在）；`403 FORBIDDEN` = 有成员身份但缺 `READ_ORG_UNIT_MEMBERS` 原子。
 */
export function classifyOrgTreeError(error: unknown): OrgTreeErrorKind {
    if (error instanceof ApiError) {
        if (error.problem.code === "ORG_UNIT_NOT_FOUND" || error.problem.status === 404) {
            return "not-found";
        }
        if (error.problem.code === "FORBIDDEN" || error.problem.status === 403) {
            return "forbidden";
        }
    }
    return "other";
}

/** 读取用户手动保存的展开集；`null` = 从未操作过（首访），与显式空数组区分。 */
function readExpandedIds(): string[] | null {
    try {
        const raw = localStorage.getItem(ORG_TREE_EXPANDED_KEY);
        if (raw === null) return null;
        const parsed: unknown = JSON.parse(raw);
        return Array.isArray(parsed)
            ? parsed.filter((x): x is string => typeof x === "string")
            : [];
    } catch {
        return null;
    }
}

function writeExpandedIds(ids: readonly string[]): void {
    try {
        localStorage.setItem(ORG_TREE_EXPANDED_KEY, JSON.stringify(ids));
    } catch {
        // 持久化 best-effort：私密窗口/配额满时退化为不记住展开，不影响读面。
    }
}

export function useOrgUnitTree(client: QueryClient = appQueryClient) {
    const storedExpandedIds = readExpandedIds();
    const roots = ref<OrgTreeItem[]>([]),
        loading = ref(false),
        error = ref<OrgTreeErrorKind | "">(""),
        errorDetail = ref(""),
        /** 搜索命中态：非 null 时渲染这份扁平列表（不再渲染树）。 */
        searchResults = ref<OrgTreeItem[] | null>(null),
        searching = ref(false),
        searchError = ref<OrgTreeErrorKind | "">(""),
        expandedIds = ref<string[]>(storedExpandedIds ?? []),
        firstVisitLimited = ref(false);
    const hasStoredExpandedPreference = storedExpandedIds !== null;

    function toItem(unit: ApiOrgUnitNode): OrgTreeItem {
        rememberUnitName(unit);
        return {
            key: unit.id,
            label: unit.name,
            unit,
            children: [],
            childrenLoaded: !unit.hasChildren,
            childrenLoading: false,
            childrenError: "",
        };
    }

    function findItem(items: readonly OrgTreeItem[], id: string): OrgTreeItem | null {
        for (const item of items) {
            if (item.key === id) return item;
            const hit = findItem(item.children, id);
            if (hit) return hit;
        }
        return null;
    }

    /** 首屏唯一请求：可见树顶（成员 = 自己的单元；实例级读者 = 全部根）。 */
    async function loadRoots(): Promise<void> {
        loading.value = true;
        error.value = "";
        errorDetail.value = "";
        try {
            roots.value = (
                await client.query({
                    queryKey: orgUnitQueryKeys.roots(),
                    queryFn: fetchOrgUnitRoots,
                })
            ).map(toItem);
        } catch (cause) {
            error.value = classifyOrgTreeError(cause);
            errorDetail.value =
                cause instanceof ApiError ? (cause.problem.detail ?? cause.message) : String(cause);
            roots.value = [];
        } finally {
            loading.value = false;
        }
    }

    /**
     * 首访展开策略。
     *
     * <p>只有**从未写过**展开键时才生效；用户手动操作过（哪怕存的是空数组）就完全按
     * 用户状态恢复。默认展开根 + 第 1 层，预算 `ORG_TREE_FIRST_VISIT_NODE_LIMIT`：
     * 根数本身超预算时一个都不展开；某个根的第 1 层会挤爆预算时跳过该根。这里只把
     * 结果写进内存 `expandedIds`，**不调用 `rememberExpanded`** —— 首访默认值不落库。</p>
     */
    async function applyFirstVisitExpansion(): Promise<void> {
        if (
            hasStoredExpandedPreference ||
            expandedIds.value.length > 0 ||
            roots.value.length === 0
        ) {
            return;
        }
        if (roots.value.length > ORG_TREE_FIRST_VISIT_NODE_LIMIT) {
            firstVisitLimited.value = true;
            return;
        }
        let budget = ORG_TREE_FIRST_VISIT_NODE_LIMIT - roots.value.length;
        const next: string[] = [];
        let limited = false;
        for (const root of roots.value) {
            if (!root.unit.hasChildren) continue;
            await ensureChildren(root.key);
            if (root.childrenError) {
                limited = true;
                continue;
            }
            const childCount = root.children.length;
            if (childCount === 0) continue;
            if (childCount > budget) {
                limited = true;
                continue;
            }
            budget -= childCount;
            next.push(root.key);
        }
        // 直接写内存，不写 localStorage：首访默认值不是用户偏好。
        expandedIds.value = next;
        firstVisitLimited.value = limited;
    }

    /** 懒加载：只有 hasChildren 且未拉取过的节点会发请求（卡面 ① 的语义本体）。 */
    async function ensureChildren(id: string): Promise<void> {
        const item =
            findItem(roots.value, id) ??
            (searchResults.value ? findItem(searchResults.value, id) : null);
        if (!item || item.childrenLoaded || item.childrenLoading) return;
        item.childrenLoading = true;
        item.childrenError = "";
        try {
            const units = await fetchChildren(client, id);
            item.children = units.map(toItem);
            item.childrenLoaded = true;
        } catch (cause) {
            item.childrenError = classifyOrgTreeError(cause);
        } finally {
            item.childrenLoading = false;
        }
    }

    /**
     * 按展开集补拉子层，**与 id 的顺序无关**。
     *
     * <p><b>为什么不能直接遍历 `expandedIds` 逐个 `ensureChildren`</b>：`loadRoots` 只建
     * **可见树顶**，每个 item 的 `children` 还是空数组 ⇒ 嵌套 id 在这一刻根本不在树里，
     * `ensureChildren` 的 `findItem` 落空后**静默 return**。于是 `[父, 子]` 正常、
     * `[子, 父]` 时子的子层再没人拉 —— chevron 向下、内容为空。
     * reka 的 `expanded` 数组顺序不由本仓控制，所以这条时好时坏，静态正则发现不了。</p>
     *
     * <p><b>做法</b>：fixed-point 反复扫描。每轮只对「已在树中、且真的需要拉」的 id 发请求；
     * 一轮下来没有任何 id 可拉就停。父层一加载，子层的 id 在下一轮自然变成可解析的，
     * 因此任意深度、任意顺序都能收敛。**没有第二种补拉逻辑** —— `onMounted` 与写后重取
     * 都调这一个函数。</p>
     *
     * <p>轮数上限取「展开集大小 + 2」：每轮至少消费一个 id 或触发一次加载，
     * 正常数据下远到不了上限；上限只是防「节点在扫描途中被别处替换」这类意外死循环。</p>
     */
    async function restoreExpanded(): Promise<void> {
        const pending = new Set(expandedIds.value);
        if (pending.size === 0) return;
        let guard = pending.size + 2;
        while (guard-- > 0) {
            const ready: string[] = [];
            for (const id of pending) {
                const item =
                    findItem(roots.value, id) ??
                    (searchResults.value ? findItem(searchResults.value, id) : null);
                // 还不在树里：父层没加载完，留到下一轮再看（这是顺序无关的关键）。
                if (!item) continue;
                // 叶子 / 已拉过 / 拉失败：都不再需要请求，移出待办（失败留给行内重试键）。
                if (!item.unit.hasChildren || item.childrenLoaded || item.childrenError) {
                    pending.delete(id);
                    continue;
                }
                if (item.childrenLoading) continue;
                ready.push(id);
            }
            if (ready.length === 0) return;
            for (const id of ready) await ensureChildren(id);
        }
    }

    /**
     * 写后重取：把**已加载的子层全部作废**。
     *
     * <p>只调 `loadRoots()` 刷新不到子层 —— `ensureChildren` 对 `childrenLoaded` 的节点
     * 直接 return（懒加载的本意）。而写操作会改 `name` / `depth` / `hasChildren` / 成员归属，
     * 这些都在子层里 ⇒ 必须先作废再按展开态重拉（禁乐观更新）。</p>
     */
    function invalidateChildren(): void {
        const walk = (items: OrgTreeItem[]): void => {
            for (const item of items) {
                item.childrenLoaded = false;
                item.childrenError = "";
                item.children = [];
                walk(item.children);
            }
        };
        walk(roots.value);
        if (searchResults.value) walk(searchResults.value);
        // 缓存的子层同样作废：否则下一次展开会命中旧结构（本地 item 已清空，缓存却还在）。
        void client.invalidateQueries({ queryKey: orgUnitQueryKeys.all });
    }

    function rememberExpanded(ids: string[]): void {
        expandedIds.value = ids;
        firstVisitLimited.value = false;
        writeExpandedIds(ids);
    }

    /** 子树内名搜。`q` 清空 ⇒ 退出搜索态、回到树（不自动重拉，树状态还在）。 */
    async function search(q: string): Promise<void> {
        const query = q.trim();
        if (!query) {
            searchResults.value = null;
            searchError.value = "";
            return;
        }
        searching.value = true;
        searchError.value = "";
        try {
            searchResults.value = (
                await client.query({
                    queryKey: orgUnitQueryKeys.search(query),
                    queryFn: () => searchOrgUnitTree(query),
                })
            ).map(toItem);
        } catch (cause) {
            searchResults.value = null;
            searchError.value = classifyOrgTreeError(cause);
        } finally {
            searching.value = false;
        }
    }

    return {
        roots,
        loading,
        error,
        errorDetail,
        searchResults,
        searching,
        searchError,
        expandedIds,
        firstVisitLimited,
        hasStoredExpandedPreference,
        loadRoots,
        applyFirstVisitExpansion,
        ensureChildren,
        restoreExpanded,
        invalidateChildren,
        rememberExpanded,
        search,
    };
}
