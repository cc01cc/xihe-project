<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import {
    ChevronDown,
    ChevronRight,
    FolderInput,
    LoaderCircle,
    Pencil,
    Plus,
    Search,
} from "@lucide/vue";
import { Tree, TreeItem } from "../../../components/ui/tree";
import { useOrgUnitTree, type OrgTreeItem } from "../composables/useOrgUnitTree";
import { api, type ApiOrgUnitNode } from "../../../composables/api";
import { toOrgWriteProblem, type OrgWriteProblemView } from "../composables/useOrgUnitWrites";

const props = defineProps<{
    /** 写操作成功后的重取令牌：父页 bump 时作废子层并重拉（J5，禁乐观更新）。 */
    refreshToken?: number;
}>();
const emit = defineEmits<{ select: [unit: ApiOrgUnitNode]; written: [] }>();
const { t } = useI18n();

const tree = useOrgUnitTree();
const query = ref("");
/**
 * task-1400 M2：选中态此前是**死变量** —— `selectedKey` 只被赋值、模板里没有读取点，
 * 而 reka 的 `selectedKeys` 只从 `modelValue` 派生 ⇒ `data-[selected]` 永不出现。
 * reka 的 `modelValue` 收的是**条目对象**（`TreeRoot.js:109` 用 `getKey` 换算），
 * 所以这里存条目本身，既驱动 `<Tree>`（浅底/加粗）也给左侧指示条用。
 */
const selectedItem = ref<OrgTreeItem | null>(null);

type NodeMode = "create" | "rename" | "move";

const nodeMode = ref<NodeMode | null>(null);
const nodeTarget = ref<OrgTreeItem | null>(null);
const nodeName = ref("");
const nodeParent = ref("__top__");
const nodeBusy = ref(false);
const nodeProblem = ref<OrgWriteProblemView | null>(null);
const nodeNotice = ref("");

function resetNodeAction(): void {
    nodeMode.value = null;
    nodeTarget.value = null;
    nodeName.value = "";
    nodeParent.value = "__top__";
    nodeProblem.value = null;
}

function focusNodeInput(): void {
    void nextTick(() => document.getElementById("org-tree-node-name-input")?.focus());
}

function beginCreate(item: OrgTreeItem): void {
    nodeNotice.value = "";
    nodeProblem.value = null;
    nodeMode.value = "create";
    nodeTarget.value = item;
    nodeName.value = "";
    focusNodeInput();
}

function beginRename(item: OrgTreeItem): void {
    nodeNotice.value = "";
    nodeProblem.value = null;
    nodeMode.value = "rename";
    nodeTarget.value = item;
    nodeName.value = item.label;
    focusNodeInput();
}

function beginMove(item: OrgTreeItem): void {
    nodeNotice.value = "";
    nodeProblem.value = null;
    nodeMode.value = "move";
    nodeTarget.value = item;
    nodeParent.value = item.unit.parentId ?? "__top__";
}

function cancelNodeAction(): void {
    resetNodeAction();
}

function collectUnits(
    items: readonly OrgTreeItem[],
    out: Array<{ id: string; label: string }> = [],
): Array<{ id: string; label: string }> {
    for (const item of items) {
        out.push({ id: item.key, label: item.label });
        collectUnits(item.children, out);
    }
    return out;
}

const moveChoices = computed(() => {
    const target = nodeTarget.value?.key;
    return collectUnits(tree.roots.value).filter((row) => row.id !== target);
});

async function submitNodeAction(): Promise<void> {
    const target = nodeTarget.value;
    const mode = nodeMode.value;
    if (!target || !mode) return;
    const name = nodeName.value.trim();
    if ((mode === "create" || mode === "rename") && !name) return;
    nodeBusy.value = true;
    nodeProblem.value = null;
    nodeNotice.value = "";
    try {
        if (mode === "create") {
            const created = await api.createOrgUnit({ name, parentId: target.key });
            tree.rememberExpanded([...new Set([...tree.expandedIds.value, target.key])]);
            if (query.value) {
                query.value = "";
                await tree.search("");
            }
            await refreshTree();
            await tree.ensureChildren(target.key);
            const next = findItem(tree.roots.value, created.id);
            if (next) {
                selectedItem.value = next;
                emit("select", next.unit);
            }
        } else if (mode === "rename") {
            const updated = await api.renameOrgUnit(target.key, name);
            if (selectedItem.value?.key === target.key) {
                selectedItem.value.unit = updated;
                selectedItem.value.label = updated.name;
                emit("select", updated);
            }
            if (query.value) {
                query.value = "";
                await tree.search("");
            }
            await refreshTree();
        } else {
            const parentId = nodeParent.value === "__top__" ? null : nodeParent.value;
            const updated = await api.moveOrgUnit(target.key, parentId);
            if (selectedItem.value?.key === target.key) {
                selectedItem.value.unit = updated;
                selectedItem.value.label = updated.name;
                emit("select", updated);
            }
            if (query.value) {
                query.value = "";
                await tree.search("");
            }
            await refreshTree();
        }
        nodeNotice.value = t("orgMembers.writeOk");
        resetNodeAction();
        emit("written");
    } catch (cause) {
        nodeProblem.value = toOrgWriteProblem(cause);
    } finally {
        nodeBusy.value = false;
    }
}

/**
 * 层级缩进：**步长 16 + 基准 8**，与工作区文件树同一套（\`TreeNodeList.vue\` 的
 * \`level * 16 + 8\`）。
 *
 * <p>task-76：此前这里还并列写着 \`FileTreeNode.vue:41\` 的 \`depth * 16 + 8\` ——
 * 那个组件是死代码（全仓 0 个 import，自 \`abccd7004\` 起被 \`TreeNodeList\` 取代），已随本卡删除。
 * 出处改指真实产品路径，否则注释成了悬空引用。</p>
 *
 * <p>task-33（用户截图报障）：本页此前**只有 loading / error 两种占位行**做了缩进
 * （且写的是 \`level * 16\`，缺基准 8），正常行一处都没有 ⇒ depth 0/1/2 的行首 x 完全相同，
 * 用户看到的"分析组在数据部下面却没有缩进"就是这个。占位态与正常态用不同基准是**同一个 bug
 * 的第二次出现**，所以两处一起收。常量只在本页定义、三处共用，模板里不出现 16/8 字面量。</p>
 *
 * <p><b>抽 helper 的人请先看这里</b>：\`16/8\` 目前有**三个副本**（上述两个文件 + 本页），
 * 统一抽走要另立卡（本卡写面只到 org-members），别只改一处。</p>
 *
 * <p>task-135（用户截图报障「组织树列表也没有缩进」）：16px 步长在**真实数据**下只有一档
 * （默认组织 + task42probe，深度 0/1），而行容器自带 px-2、左侧又固定让出 28px chevron 列，
 * 16px 的位移被这两样稀释掉，肉眼看等于没有缩进。两件事一起改：</p>
 * <ul>
 *   <li>步长 16 → <b>24</b>（判据 ≥20；三层读数是 8 / 32 / 56）；</li>
 *   <li>每层补 <b>1px 引导线</b>（--border），落在**祖先缩进带的中点**
 *       （8 + i*24 + 12 ⇒ 20 / 44 / …），让「谁是谁的子节点」不再只靠文字起点差。</li>
 * </ul>
 * <p>引导线绝对定位在行内、pointer-events-none，行首底色不受影响。</p>
 *
 * <p>task-922 B（用户截图）：缩进改挂在**整行**（`TreeItem` 的 paddingLeft），chevron 与文字
 * 一起右移 —— task-33 只缩 label 时折叠箭头逐行对齐，用户读不出层级。行背景仍铺满整行。</p>
 */
const INDENT_STEP = 24;
const INDENT_BASE = 8;
/**
 * reka 的 `flattenItems` 给的是 **1 基** `level`（根节点 = 1，实测：根行按 `level * 16` 得到
 * 24px）⇒ 这里减 1 换成 0 基深度，最上层才是基准 8px，与文件树的 `depth * 16 + 8`（depth 0 起）对齐。
 * 写成 `level - 1` 而不是改模板里的调用点：调用点三处都只说"第几层"，换算只在这里做。
 */
const indentOf = (level: number) => INDENT_BASE + (level - 1) * INDENT_STEP;
/**
 * 引导线偏移（task-135）：第 level 层有 level - 1 条线，第 i 条（0 基）落在**第 i 层缩进带的中点**。
 * 8 + i*24 + 12 ⇒ level 2 = [20]，level 3 = [20, 44]，与行 padding-left（8 / 32 / 56）同源同常量，
 * 模板里不出现 20/44 字面量（单测钉的就是这个同源关系）。
 */
const guideLinesOf = (level: number) =>
    Array.from(
        { length: Math.max(level - 1, 0) },
        (_, i) => INDENT_BASE + i * INDENT_STEP + INDENT_STEP / 2,
    );

/**
 * 展开 = 懒加载的扳机。reka 把展开态写进 expandedIds ⇒ 对每个**新展开**的节点
 * 调 ensureChildren（内部按 hasChildren / 已拉取去重——重复展开/搜索命中不重复发请求），
 * 同时把展开集落 localStorage（M3-1「记住展开」）。
 */
const expandedProxy = computed({
    get: () => tree.expandedIds.value,
    set: (ids: string[]) => {
        for (const id of ids) void tree.ensureChildren(id);
        tree.rememberExpanded(ids);
    },
});

/** 搜索命中态渲染扁平结果；否则渲染树。 */
const items = computed<OrgTreeItem[]>(() => tree.searchResults.value ?? tree.roots.value);

/** 展开 watch 会在子级未拉取时先发生：getChildren 在加载中/失败时给**占位子项**，
 * 渲染成一行状态（转圈 / 错误+重试），加载完成后被真实子级替换。 */
const LOADING_SUFFIX = "::loading",
    ERROR_SUFFIX = "::error";

function placeholderOf(item: OrgTreeItem, suffix: string): OrgTreeItem {
    return {
        key: item.key + suffix,
        label: "",
        unit: { id: "", name: "", parentId: null, depth: item.unit.depth + 1, hasChildren: false },
        children: [],
        childrenLoaded: true,
        childrenLoading: false,
        childrenError: "",
    };
}

function childrenOf(item: OrgTreeItem): OrgTreeItem[] | undefined {
    if (item.childrenLoading) return [placeholderOf(item, LOADING_SUFFIX)];
    if (item.childrenError) return [placeholderOf(item, ERROR_SUFFIX)];
    /**
     * task-1418：reka 的 `hasChildren` 是 `!!getChildren(item)`（`TreeRoot.js:118`），
     * 空数组也是**真值** ⇒ 无子层的行照样长出 chevron，点开是空的（同形死箭头）。两处收掉：
     * - **搜索态**：命中结果是扁平列表，没有子列表可展开 ⇒ 不给 `children`；
     * - **叶子**：`hasChildren=false` ⇒ 不给 `children`（与下方模板「叶子行没有 chevron」一致）。
     * 有子层但还没拉过的节点必须继续返回数组，否则 chevron 消失、懒加载没有扳机。
     */
    if (tree.searchResults.value !== null) return undefined;
    if (!item.unit.hasChildren && item.children.length === 0) return undefined;
    return item.children;
}

const getKey = (item: OrgTreeItem) => item.key;
const getChildren = (item: OrgTreeItem) => childrenOf(item);

/**
 * **行点击 = 选中，只走 chevron 才展开/收起**。
 *
 * <p>为什么不用 reka 的行默认行为（实测 reka `TreeItem.js:152-154` 的行 onClick =
 * select **+** toggle）：在读面里"点一下父单元想选中它"会顺手把子树收起 —— 用户刚展开的层级
 * 白展开了，而右栏此时还显示着该子树成员（左收右展的错位）。所以行的内容区
 * `@click.stop` 后只调 `handleSelect`（reka 的纯 select，不 toggle），展开只认 chevron 的
 * `handleToggle`。键盘 Enter/Space 仍走 reka 默认（select + toggle），与既有树控件一致。</p>
 */
function pick(item: OrgTreeItem, select: () => void) {
    if (item.key.endsWith(LOADING_SUFFIX) || item.key.endsWith(ERROR_SUFFIX)) return;
    select();
    selectedItem.value = item;
    emit("select", item.unit);
}

function onSelect(next: OrgTreeItem | OrgTreeItem[] | undefined) {
    const single = Array.isArray(next) ? next[0] : next;
    if (!single || single.key.endsWith(LOADING_SUFFIX) || single.key.endsWith(ERROR_SUFFIX)) {
        return;
    }
    selectedItem.value = single;
    emit("select", single.unit);
}

/** 名搜防抖 200ms；退出搜索（清空）不自动重拉树，树状态原样保留。 */
let debounce: ReturnType<typeof setTimeout> | null = null;
watch(query, (q) => {
    if (debounce) clearTimeout(debounce);
    debounce = setTimeout(() => void tree.search(q), 200);
});

/**
 * task-1400 M3 / M6：
 * - M3：进页默认选中（并广播）第一个根单元 —— 首屏右栏直接出成员表，而不是先让用户
 *   在左栏点一下才知道要看谁；`selectedKey` 同时是树 `model-value` 的来源，选中态因此可见。
 * - M6：展开集是从 localStorage 恢复的（`useOrgUnitTree:149`），但恢复的只是 id 集合；
 *   子节点要靠 `ensureChildren` 拉。此前只有用户点 chevron 才会触发，刷新后「记得展开」
 *   却显示成收起 —— 这里按恢复的展开集补拉，复用写后重取（下面 watch）的同一段逻辑。
 *
 * <p><b>task-1418：M6 的补拉原先写成 `for (…) await ensureChildren(id)`，是顺序相关的</b> ——
 * `loadRoots` 只建可见树顶，嵌套 id 此刻不在树里，`ensureChildren` 的 `findItem` 落空后
 * 静默 return。localStorage 里是 `[子, 父]` 时子的子层再没人拉 ⇒ chevron 向下、内容为空。
 * reka 的 `expanded` 数组顺序不由本仓控制，所以这条时好时坏。现在统一交给
 * `tree.restoreExpanded()`（fixed-point 扫描，任意深度/任意顺序都收敛），
 * **不存在第二份补拉逻辑** —— 本处与下面 watch 都调它。</p>
 */
onMounted(async () => {
    await tree.loadRoots();
    await tree.restoreExpanded();
    const first = tree.roots.value[0];
    if (first && !selectedItem.value) {
        selectedItem.value = first;
        emit("select", first.unit);
    }
});

/**
 * 写后重取：顶层重拉 + 已展开的节点按原展开态重拉。
 * 顺序不能换 —— 先 invalidate 再 loadRoots，否则 loadRoots 刚建的树会被 ensureChildren 的
 * `childrenLoaded` 短路（写操作改的 name/depth/hasChildren 都在子层）。
 */
async function refreshTree(): Promise<void> {
    const selectedKey = selectedItem.value?.key ?? null;
    tree.invalidateChildren();
    await tree.loadRoots();
    // task-1418：与 onMounted 同一份补拉逻辑（顺序无关），别再写第二个 for 循环。
    await tree.restoreExpanded();
    if (!selectedKey) return;
    const next =
        findItem(tree.roots.value, selectedKey) ??
        (tree.searchResults.value ? findItem(tree.searchResults.value, selectedKey) : null);
    if (!next) return;
    selectedItem.value = next;
    emit("select", next.unit);
}

watch(
    () => props.refreshToken,
    () => void refreshTree(),
);

/**
 * 写入后揭示结果：把某单元标记为展开并拉它的子层。
 *
 * <p>新建子单元落在当前选中单元下；若那个单元在树上是收起的，重取之后新节点依然不出现 ——
 * 用户只看到「已提交」却找不到东西（task-136 真栈实测 2026-11-21）。这里只做「展开 + 拉子层」，
 * 不往本地塞任何节点：节点永远来自服务端读面（J5）。</p>
 */
async function expandUnit(id: string): Promise<void> {
    if (!findItem(tree.roots.value, id) && !findItem(tree.searchResults.value ?? [], id)) return;
    tree.rememberExpanded([id]);
    await tree.ensureChildren(id);
}

function findItem(nodes: readonly OrgTreeItem[], id: string): OrgTreeItem | null {
    for (const item of nodes) {
        if (item.key === id) return item;
        const hit = findItem(item.children, id);
        if (hit) return hit;
    }
    return null;
}

defineExpose({ expandUnit });

/**
 * 树级错误文案（卡面 ② 在列表侧还有一份同款判据）：404 与 403 不许混 ——
 * not-found 是「单元不存在 / 你不是任何单元的成员」，atom-denied 是「缺 READ_ORG_UNIT_MEMBERS
 * 原子」。"other" 才有重试键；404/403 重试没有意义（状态不会自己变）。
 */
const errorTitle = computed(() =>
    tree.error.value === "not-found"
        ? t("orgMembers.notFoundTitle")
        : tree.error.value === "forbidden"
          ? t("orgMembers.atomDeniedTitle")
          : t("orgMembers.treeError"),
);
const errorDesc = computed(() =>
    tree.error.value === "not-found"
        ? t("orgMembers.notFoundDesc")
        : tree.error.value === "forbidden"
          ? t("orgMembers.atomDeniedDesc")
          : tree.errorDetail.value,
);

function retryChildren(item: OrgTreeItem) {
    void tree.ensureChildren(item.key.replace(ERROR_SUFFIX, ""));
}
</script>

<template>
    <div class="flex h-full min-h-0 flex-col" data-testid="org-tree-panel">
        <div class="border-b p-3">
            <div class="relative">
                <Search class="absolute top-2 left-2 size-4 text-muted-foreground" />
                <input
                    v-model="query"
                    type="search"
                    data-testid="org-tree-search"
                    :placeholder="t('orgMembers.searchPlaceholder')"
                    class="w-full rounded-md border bg-background py-1.5 pr-2 pl-8 text-sm outline-none focus-visible:ring-2 focus-visible:ring-ring/50"
                />
            </div>
            <p
                v-if="nodeNotice"
                data-testid="org-tree-notice"
                class="mt-2 text-xs text-muted-foreground"
            >
                {{ nodeNotice }}
            </p>
        </div>
        <div class="min-h-0 flex-1 overflow-y-auto p-2">
            <p
                v-if="tree.loading.value"
                data-testid="org-tree-loading"
                class="p-3 text-sm text-muted-foreground"
            >
                {{ t("orgMembers.treeLoading") }}
            </p>
            <div v-else-if="tree.error.value" data-testid="org-tree-error" class="p-3">
                <p class="text-sm font-medium">{{ errorTitle }}</p>
                <p class="mt-1 text-sm text-muted-foreground">{{ errorDesc }}</p>
                <button
                    v-if="tree.error.value === 'other'"
                    type="button"
                    data-testid="org-tree-retry"
                    class="mt-2 rounded-md border px-2 py-1 text-sm hover:bg-accent"
                    @click="void tree.loadRoots()"
                >
                    {{ t("orgMembers.retry") }}
                </button>
            </div>
            <p
                v-else-if="!items.length && tree.searchResults.value === null"
                data-testid="org-tree-empty"
                class="p-3 text-sm text-muted-foreground"
            >
                {{ t("orgMembers.treeEmpty") }}
            </p>
            <p
                v-else-if="!items.length"
                data-testid="org-tree-search-empty"
                class="p-3 text-sm text-muted-foreground"
            >
                {{ t("orgMembers.searchEmpty") }}
            </p>
            <Tree
                v-else
                :items="items"
                :get-key="getKey"
                :get-children="getChildren"
                :model-value="selectedItem ?? undefined"
                v-model:expanded="expandedProxy"
                :default-value="undefined"
                @update:model-value="onSelect"
            >
                <template #default="{ flattenItems }">
                    <TreeItem
                        v-for="fi in flattenItems"
                        :key="fi._id"
                        v-slot="{ isExpanded, handleToggle, handleSelect }"
                        v-bind="fi.bind"
                        :data-testid="'org-tree-node-' + fi.value.key"
                        class="group relative flex min-h-8 w-full items-center gap-1 rounded-md px-2 py-1 text-sm outline-none focus-visible:ring-2 focus-visible:ring-ring/50 data-[selected]:bg-accent data-[selected]:font-semibold"
                        :style="{ paddingLeft: indentOf(fi.level) + 'px' }"
                    >
                        <!--
                            task-1400 M2：选中态此前**根本没生效** —— `<Tree>` 没接
                            `model-value`（reka 的 `selectedKeys` 只从它派生），所以
                            `data-[selected]` 永远不出现，左边浅底与加粗都是死样式。
                            这里补一条 2px 的左侧指示条（不占布局：绝对定位铺在行内），
                            与浅底 + 加粗一起构成「当前单元」的三重提示。
                        -->
                        <span
                            v-if="fi.value.key === selectedItem?.key"
                            aria-hidden="true"
                            data-selected-indicator
                            class="pointer-events-none absolute inset-y-0 start-0 w-0.5 rounded-full bg-primary"
                        />
                        <!--
                            task-922 B（用户截图：`默认组织` / `负责人组` / `执行组` 的箭头左缘同一 x）：
                            缩进必须作用在**整行内容起点**（chevron 与文字一起右移）。task-33 只缩
                            label、chevron 钉死在行首 ⇒ 最显眼的折叠箭头仍然逐行对齐，层级看不出来。
                            内联 paddingLeft 覆盖 `px-2` 的左内距、保留右内距；背景仍铺满整行，
                            hover/选中底色边界不动。公式：8 + (level - 1) * 24px。
                        -->
                        <!-- 引导线仍在第 i 层缩进带中点（8 + i*24 + 12）；绝对定位相对整行。 -->
                        <span
                            v-for="left in guideLinesOf(fi.level)"
                            :key="left"
                            aria-hidden="true"
                            data-guide-line
                            class="pointer-events-none absolute top-0 bottom-0 w-px bg-border"
                            :style="{ left: left + 'px' }"
                        />
                        <span
                            v-if="fi.value.key.endsWith(LOADING_SUFFIX)"
                            class="flex items-center gap-2 text-muted-foreground"
                        >
                            <LoaderCircle class="size-4 animate-spin" />
                            {{ t("orgMembers.treeLoading") }}
                        </span>
                        <span
                            v-else-if="fi.value.key.endsWith(ERROR_SUFFIX)"
                            class="flex items-center gap-2"
                        >
                            <span class="text-muted-foreground">{{
                                t("orgMembers.treeError")
                            }}</span>
                            <button
                                type="button"
                                class="text-primary underline-offset-2 hover:underline"
                                @click.stop="retryChildren(fi.value)"
                            >
                                {{ t("orgMembers.retry") }}
                            </button>
                        </span>
                        <template v-else>
                            <!--
                                task-10 / batch-2 ④（触控）：WCAG 2.2 SC 2.5.8 要求 24×24 CSS px。
                                原先 `p-0.5` + `size-4` 图标，3.5px 栅格下是 1.75×2 + 14 = **17.5px**，
                                低于门槛（4px 栅格同一组类是 2×2 + 16 = **20px**，同样低于 24）。
                                改为 `min-h-7 min-w-7`：**本仓 `--spacing` = 4px**（`styles/main.css:290`
                                的 `@theme` 默认；D-1842 删掉了此前的 3.5px 覆盖）⇒ 7 步 = **28px**
                                才是带余量的 24 档；`h-6`/`size-6` 今天是 24px，恰好压在下限上
                                （零余量），别当富余档用。
                                图标不上放大（仍 size-4），只把命中区顶到门槛以上；叶子行占位同步宽到 w-7，
                                否则父行与叶子行的 label 会错开（定格宽差：3.5px 栅格 24.5 − 14 = 10.5px；
                                4px 栅格 28 − 16 = 12px）。
                            -->
                            <button
                                v-if="fi.hasChildren"
                                type="button"
                                :aria-label="
                                    isExpanded ? t('orgMembers.collapse') : t('orgMembers.expand')
                                "
                                :data-testid="'org-tree-toggle-' + fi.value.key"
                                class="inline-flex min-h-7 min-w-7 shrink-0 items-center justify-center rounded hover:bg-accent"
                                @click.stop="handleToggle"
                            >
                                <ChevronDown v-if="isExpanded" class="size-4" />
                                <ChevronRight v-else class="size-4" />
                            </button>
                            <!-- 与上面的 min-w-7 对齐（叶子行没有 chevron，但仍占同宽） -->
                            <span v-else class="min-w-7 shrink-0" />
                            <button
                                type="button"
                                class="min-w-0 flex-1 truncate text-left"
                                :data-testid="'org-tree-label-' + fi.value.key"
                                @click.stop="pick(fi.value, handleSelect)"
                                @dblclick.stop="beginRename(fi.value)"
                                @keydown.f2.prevent="beginRename(fi.value)"
                            >
                                {{ fi.value.label }}
                            </button>
                            <span
                                class="absolute end-1 top-1/2 z-10 flex -translate-y-1/2 items-center gap-0.5 rounded bg-card/90 px-0.5 transition"
                                :class="
                                    fi.value.key === selectedItem?.key
                                        ? 'pointer-events-auto opacity-100'
                                        : 'pointer-events-none opacity-0 group-focus-within:pointer-events-auto group-focus-within:opacity-100 group-hover:pointer-events-auto group-hover:opacity-100'
                                "
                            >
                                <button
                                    type="button"
                                    class="inline-flex min-h-7 min-w-7 items-center justify-center rounded text-muted-foreground hover:bg-accent hover:text-foreground"
                                    :aria-label="t('orgMembers.writeNewUnit')"
                                    :title="t('orgMembers.writeNewUnit')"
                                    :data-testid="'org-tree-add-child-' + fi.value.key"
                                    @click.stop="beginCreate(fi.value)"
                                >
                                    <Plus class="size-4" />
                                </button>
                                <button
                                    type="button"
                                    class="inline-flex min-h-7 min-w-7 items-center justify-center rounded text-muted-foreground hover:bg-accent hover:text-foreground"
                                    :aria-label="t('orgMembers.writeRename')"
                                    :title="t('orgMembers.writeRename')"
                                    :data-testid="'org-tree-rename-' + fi.value.key"
                                    @click.stop="beginRename(fi.value)"
                                >
                                    <Pencil class="size-3.5" />
                                </button>
                                <button
                                    type="button"
                                    class="inline-flex min-h-7 min-w-7 items-center justify-center rounded text-muted-foreground hover:bg-accent hover:text-foreground"
                                    :aria-label="t('orgMembers.writeMove')"
                                    :title="t('orgMembers.writeMove')"
                                    :data-testid="'org-tree-move-' + fi.value.key"
                                    @click.stop="beginMove(fi.value)"
                                >
                                    <FolderInput class="size-3.5" />
                                </button>
                            </span>
                            <div
                                v-if="nodeMode && nodeTarget?.key === fi.value.key"
                                class="absolute start-2 top-full z-30 mt-1 w-72 rounded-md border bg-popover p-2 shadow-lg"
                                @click.stop
                            >
                                <p class="text-xs font-medium">
                                    {{
                                        nodeMode === "create"
                                            ? t("orgMembers.writeNewUnit")
                                            : nodeMode === "rename"
                                              ? t("orgMembers.writeRename")
                                              : t("orgMembers.writeMove")
                                    }}
                                </p>
                                <div v-if="nodeMode !== 'move'" class="mt-1 flex gap-1">
                                    <input
                                        id="org-tree-node-name-input"
                                        v-model="nodeName"
                                        type="text"
                                        maxlength="120"
                                        class="min-w-0 flex-1 rounded-md border bg-background px-2 py-1 text-sm outline-none focus-visible:ring-2 focus-visible:ring-ring/50"
                                        :aria-label="t('orgMembers.writeNameLabel')"
                                        :data-testid="'org-tree-node-name-' + fi.value.key"
                                        @keydown.enter.prevent="void submitNodeAction()"
                                        @keydown.esc.prevent="cancelNodeAction"
                                    />
                                    <button
                                        type="button"
                                        class="inline-flex min-h-7 items-center rounded-md border px-2 text-xs hover:bg-accent disabled:opacity-50"
                                        :disabled="nodeBusy || !nodeName.trim()"
                                        :data-testid="'org-tree-node-submit-' + fi.value.key"
                                        @click="void submitNodeAction()"
                                    >
                                        {{
                                            nodeBusy
                                                ? t("orgMembers.writeBusy")
                                                : t("orgMembers.writeSubmit")
                                        }}
                                    </button>
                                    <button
                                        type="button"
                                        class="inline-flex min-h-7 items-center rounded-md px-2 text-xs hover:bg-accent"
                                        :disabled="nodeBusy"
                                        @click="cancelNodeAction"
                                    >
                                        {{ t("orgMembers.writeCancel") }}
                                    </button>
                                </div>
                                <div v-else class="mt-1 space-y-1">
                                    <select
                                        v-model="nodeParent"
                                        class="w-full rounded-md border bg-background px-2 py-1 text-sm outline-none focus-visible:ring-2 focus-visible:ring-ring/50"
                                        :aria-label="t('orgMembers.writeParentLabel')"
                                        :data-testid="'org-tree-node-parent-' + fi.value.key"
                                    >
                                        <option value="__top__">
                                            {{ t("orgMembers.writeParentTop") }}
                                        </option>
                                        <option
                                            v-for="row in moveChoices"
                                            :key="row.id"
                                            :value="row.id"
                                        >
                                            {{ row.label }}
                                        </option>
                                    </select>
                                    <div class="flex justify-end gap-1">
                                        <button
                                            type="button"
                                            class="inline-flex min-h-7 items-center rounded-md border px-2 text-xs hover:bg-accent disabled:opacity-50"
                                            :disabled="nodeBusy"
                                            :data-testid="'org-tree-node-submit-' + fi.value.key"
                                            @click="void submitNodeAction()"
                                        >
                                            {{
                                                nodeBusy
                                                    ? t("orgMembers.writeBusy")
                                                    : t("orgMembers.writeSubmit")
                                            }}
                                        </button>
                                        <button
                                            type="button"
                                            class="inline-flex min-h-7 items-center rounded-md px-2 text-xs hover:bg-accent"
                                            :disabled="nodeBusy"
                                            @click="cancelNodeAction"
                                        >
                                            {{ t("orgMembers.writeCancel") }}
                                        </button>
                                    </div>
                                </div>
                                <p
                                    v-if="nodeMode === 'create'"
                                    class="mt-1 text-[11px] text-muted-foreground"
                                >
                                    {{ t("orgMembers.writeNewUnitDesc") }}
                                </p>
                                <p
                                    v-else-if="nodeMode === 'move'"
                                    class="mt-1 text-[11px] text-muted-foreground"
                                >
                                    {{ t("orgMembers.writeParentScan") }}
                                </p>
                                <p
                                    v-if="nodeProblem"
                                    class="mt-1 font-mono text-[11px] break-words text-destructive"
                                    :data-testid="'org-tree-node-problem-' + fi.value.key"
                                >
                                    {{ nodeProblem.code || nodeProblem.status }} ·
                                    {{ nodeProblem.detail || "—" }}
                                </p>
                            </div>
                        </template>
                    </TreeItem>
                </template>
            </Tree>
        </div>
    </div>
</template>
