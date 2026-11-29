<script setup lang="ts">
import { nextTick, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import { useMediaQuery } from "@vueuse/core";
import OrgUnitTreePanel from "../components/OrgUnitTreePanel.vue";
import OrgUnitMemberList from "../components/OrgUnitMemberList.vue";
import { api, type ApiOrgUnitNode } from "../../../composables/api";
import { ORG_TREE_MIN_WIDTH, useOrgTreeWidth } from "../composables/useOrgTreeWidth";

const { t } = useI18n();

/**
 * PLAN-0773 M3（task-240，Lead 2026-11-13 裁 (a)）：组织成员 = **全局模块**（实例级面）。
 * org-units 契约明写「org 与 workspace 平行、不过滤工作区」（openapi.yaml listOrgUnits）
 * ⇒ 本页不挂任何工作区上下文；与工作区容器页 /workspace/:id/members（成员**资格**面，
 * task-236）是两个面，入口也不共享（全局 rail 第 4 项 vs 工作区二级导航）。
 */
const selectedUnit = ref<ApiOrgUnitNode | null>(null);
const treePanel = ref<InstanceType<typeof OrgUnitTreePanel> | null>(null);
const memberList = ref<InstanceType<typeof OrgUnitMemberList> | null>(null);
const treeReady = ref(false);
const deepLinkNotice = ref(false);
const route = useRoute();
const router = useRouter();
let deepLinkSequence = 0;

watch(
    () => [treeReady.value, route.query.member] as const,
    async ([ready, raw]) => {
        if (!ready || raw === undefined) return;
        const sequence = ++deepLinkSequence;
        deepLinkNotice.value = false;
        void router.replace({ query: { ...route.query, member: undefined } });
        const match =
            typeof raw === "string"
                ? /^(human|agent_principal):([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i.exec(
                      raw,
                  )
                : null;
        const unitId = selectedUnit.value?.id;
        if (!match || !unitId || !treePanel.value) {
            deepLinkNotice.value = true;
            return;
        }
        const [kind, id] = [match[1], match[2].toLowerCase()];
        try {
            for (const unit of treePanel.value.loadedUnits(unitId)) {
                const members = await api.listOrgUnitMembers(unit.id, {
                    includeDescendants: false,
                });
                if (sequence !== deepLinkSequence || selectedUnit.value?.id !== unitId) return;
                const member = members.find(
                    (row) => row.memberKind === kind && row.memberId.toLowerCase() === id,
                );
                if (!member) continue;
                if (!(await treePanel.value.selectLoadedUnit(unit.id))) break;
                await nextTick();
                if (sequence !== deepLinkSequence || selectedUnit.value?.id !== unit.id) return;
                if (!memberList.value) break;
                memberList.value.openDetail({
                    ...member,
                    ownership: member.memberKind === "human" ? "USER" : null,
                });
                return;
            }
        } catch {
            // A denied or unavailable read has the same visible outcome as a missing member.
        }
        if (sequence === deepLinkSequence) deepLinkNotice.value = true;
    },
    { immediate: true },
);
const stacked = useMediaQuery("(max-width: 1023px)");

/** task-1511：左树可拖拽，宽度 [240, 520] 且 ≤ 容器 40%，双击复位，localStorage 记忆。 */
const workspaceRef = ref<HTMLElement | null>(null);
const {
    width: treeWidthPx,
    maxWidth: treeWidthMaxPx,
    dragging: treeResizing,
    attach: attachTreeWidth,
    onPointerDown: onTreeResizePointerDown,
    onPointerMove: onTreeResizePointerMove,
    onPointerUp: onTreeResizePointerUp,
    onKeydown: onTreeResizeKeydown,
    onDoubleClick: onTreeResizeDoubleClick,
} = useOrgTreeWidth({ containerRef: workspaceRef });
onMounted(() => attachTreeWidth());

function onSelect(unit: ApiOrgUnitNode) {
    selectedUnit.value = unit;
}

/**
 * task-1449：写操作全部下沉到树节点与成员表行内。
 * 写成功后只 bump 成员表令牌，让服务端读面重新算 name/depth/hasChildren/orgUnitId；
 * 树自己的写后重取由 `OrgUnitTreePanel` 内部完成（J5，禁乐观更新）。
 */
const memberRefresh = ref(0);

function onTreeWritten(): void {
    memberRefresh.value += 1;
}
</script>

<template>
    <!-- task-22（task-34 改白残项）：页面底与设置区同形态；task-1481 起卡片单独承担白底。
         task-81：本页直挂 ModuleStage（上方没有 layout 给 main），故页面根由 section 改为 **main**，
         给出顶层 landmark（W3C ARIA APG · Main Landmark：每页一个、应为顶层地标、用 main 元素定义）。
         class 与 data-testid 一字未动 ⇒ 盒子与既有选择器不变；旧注释那句「本页没有 <main>」已随本次改动过期，
         留着会让下一个人照着它再判一次缺。

         task-135（用户截图报障「组织成员页都没法滚动」）：本页是**直挂 ModuleStage 的顶层路由页**
         （router/index.ts 的 /members 记录无 layout），而 ModuleStage 是 overflow-hidden 的裁剪盒
         ⇒ 页面根不声明滚动就永远滚不动（改前实测 1920×1080：main 高 1080 / 内容 4123 /
         overflowY=visible，滚的是外层 module-stage）。故本 main 自己当滚动容器：
         flex-1 拿满舞台高度、min-h-0 允许收缩、overflow-y-auto 承担滚动。
         结构门 internal/A03-xihe/scripts/check-ui-route-scroll.mjs 钉的就是这条判据。 -->
    <!-- task-1488：工作台式双列，页头固定，树与主表各自吃满剩余高度并内部滚动。 -->
    <main
        id="main-content"
        tabindex="-1"
        class="flex h-full min-h-0 flex-1 flex-col overflow-hidden bg-background"
        data-testid="org-members-page"
    >
        <header class="shrink-0 border-b">
            <div class="w-full px-6 pt-4 pb-3" data-testid="org-members-header">
                <h1
                    data-testid="org-members-title"
                    class="text-2xl leading-tight font-semibold tracking-tight"
                >
                    {{ t("orgMembers.title") }}
                </h1>
                <p class="mt-1 max-w-3xl text-sm text-muted-foreground">
                    {{ t("orgMembers.desc") }}
                </p>
            </div>
        </header>
        <!--
            task-1488：结构借鉴 AppLayout「左 panel + 主列」。
            task-1511：左树宽度可拖拽（240–520px 且 ≤ 容器 40%，双击复位，本地记忆）；
            组织树不折叠，宽度只由分隔条决定；<1024 退化为上下堆叠且不渲染分隔条。
        -->
        <div
            ref="workspaceRef"
            class="flex min-h-0 w-full flex-1 gap-4 px-6 py-6 max-lg:flex-col"
            data-testid="org-members-workspace"
        >
            <aside
                class="flex min-h-0 shrink-0 flex-col overflow-hidden bg-background max-lg:w-full max-lg:flex-1 max-lg:border-b"
                :style="!stacked ? { width: `${treeWidthPx}px` } : undefined"
                data-testid="org-tree-scope"
            >
                <OrgUnitTreePanel
                    ref="treePanel"
                    class="min-h-0 flex-1"
                    @select="onSelect"
                    @written="onTreeWritten"
                    @ready="treeReady = true"
                />
            </aside>
            <div
                v-if="!stacked"
                role="separator"
                aria-orientation="vertical"
                :aria-label="t('orgMembers.resizeTree')"
                :aria-valuenow="treeWidthPx"
                :aria-valuemin="ORG_TREE_MIN_WIDTH"
                :aria-valuemax="treeWidthMaxPx"
                tabindex="0"
                data-testid="org-tree-resizer"
                class="group/resizer relative -mx-2 flex w-4 shrink-0 cursor-col-resize touch-none items-center justify-center focus-visible:outline-none max-lg:hidden"
                :class="treeResizing ? 'bg-primary/10' : ''"
                @pointerdown="onTreeResizePointerDown"
                @pointermove="onTreeResizePointerMove"
                @pointerup="onTreeResizePointerUp"
                @pointercancel="onTreeResizePointerUp"
                @keydown="onTreeResizeKeydown"
                @dblclick="onTreeResizeDoubleClick"
            >
                <span
                    aria-hidden="true"
                    class="h-full w-px bg-border transition-colors group-hover/resizer:bg-primary/40 group-focus-visible/resizer:bg-primary/60"
                />
            </div>
            <section class="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden">
                <p
                    v-if="deepLinkNotice"
                    role="status"
                    class="px-3 py-2 text-sm text-muted-foreground"
                >
                    {{ t("orgMembers.filterNoMatch") }}
                </p>
                <OrgUnitMemberList
                    ref="memberList"
                    class="min-h-0 flex-1"
                    :unit="selectedUnit"
                    :refresh-token="memberRefresh"
                />
            </section>
        </div>
    </main>
</template>
