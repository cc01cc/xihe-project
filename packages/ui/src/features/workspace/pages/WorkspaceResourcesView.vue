<script setup lang="ts">
import { computed, defineAsyncComponent, markRaw, ref, watch, type Component } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useRuntimeT, useT } from "@/i18n/useT";
import { Button } from "../../../components/ui/button";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../components/ui/collapsible";
import {
    RESOURCE_DEFS,
    resourceDef,
    resourcePath,
    workspaceLayerMoved,
    type ResourceId,
    type ResourceLayer,
} from "../../../lib/settingsIa";
import { RESOURCE_VIEWS } from "../../../lib/resourceViews";
import ToolDescriptorsView from "../../../views/resources/ToolDescriptorsView.vue";
import ResourcePaneLoading from "../components/ResourcePaneLoading.vue";

/**
 * `/workspace/:id/resources` —— 本工作区的资源页。
 *
 * <p><b>形态：复用既有资源视图，由本页把层钉死为「本工作区」</b>。三点约束：</p>
 * <ul>
 *   <li><b>不新写面板</b>：渲染的就是既有那批组件（`WorkspaceSkillsPanel` / `WorkspaceMcpPanel` /
 *       `CredentialsPanel ownerType=WORKSPACE` / `WorkspaceAgentsPanel`）。第二套实现会让两个入口的
 *       文案与权限各自漂移。</li>
 *   <li><b>不复用 `ResourcesLayout`</b>：那会把**层 tab** 一起带出来，用户能一键切到平台/用户层，
 *       与本页「层固定」直接冲突（`?layer` 还能被手改）。</li>
 *   <li><b>不把 `/resources/<id>?layer=WORKSPACE` 当工作区资源页</b>：URL 里没有工作区身份。</li>
 * </ul>
 *
 * <p><b>「已迁资源」的处理</b>：MCP 与技能的**本工作区层**住在工作区设置 ⇒ 这两个资源
 * **不出现在本页页签里**。本页**不给任何指路提示**：深链 `?resource=mcp` **静默回落**到首个
 * 可用资源（凭据）—— MVP 前不留「请到别处」的空壳面。凭据（以及真正落在本层的资源）照常渲染面板。</p>
 *
 * <p><b>三个 SSOT 纪律（这页自己不持有一份清单）</b>：</p>
 * <ol>
 *   <li>资源清单 = `RESOURCE_DEFS` 里**真实有 WORKSPACE 层**的那些（`layerRules`），只在本文件
 *       派生一次；页面不写死 `["skills","mcp",...]`。**`knowledge` 因此自然不入选** ——
 *       它的 `layerRules` 为空（CP 无库实体），所以这是**派生结果**而不是白名单过滤；
 *       已迁资源同样来自派生（`workspaceLayerMoved()` 读同一份 `WORKSPACE_SETTINGS_RESOURCE_IDS`）</li>
 *   <li>「哪个 id 对应哪个组件」= `lib/resourceViews.ts` 的唯一映射（路由与这页**都读它**）</li>
 *   <li>层标签 = 既有 `resources.layerTab.<资源>.<层>` i18n 键（全局资源页的层 tab 用的同一批），
 *       本页不新增第二套层名文案</li>
 * </ol>
 *
 * <p><b>平台/用户层在本页只作「只读引用」</b>：给出指向 `/resources/<id>?layer=…` 的链接，
 * 不在本页渲染它们的编辑面 —— 否则本页就成了「层 tab 的另一种写法」。</p>
 */
const WORKSPACE_LAYER: ResourceLayer = "WORKSPACE";

/** 派生口径 ①：`RESOURCE_DEFS` 里有 WORKSPACE 层的资源（顺序即矩阵顺序）—— 用于**深链校验**。 */
const WORKSPACE_LAYER_RESOURCE_IDS: readonly ResourceId[] = RESOURCE_DEFS.filter((def) =>
    def.layerRules.some((rule) => rule.layer === WORKSPACE_LAYER),
).map((def) => def.id);

/** 工具参数是资源页的宿主面，不是 `RESOURCE_DEFS` 实体；它复用 descriptor 详情组件。 */
const TOOL_PARAMETERS_TAB = "tool-parameters";
type WorkspaceResourceTab = ResourceId | typeof TOOL_PARAMETERS_TAB;

/**
 * 页签 = 「有 WORKSPACE 层的资源」减去「已迁到工作区设置」的层。
 * 本页不单独持有「已迁清单」，过滤掉即可。
 */
const TAB_RESOURCE_IDS: readonly ResourceId[] = WORKSPACE_LAYER_RESOURCE_IDS.filter(
    (id) => !workspaceLayerMoved(id),
);
const TAB_IDS: readonly WorkspaceResourceTab[] = [...TAB_RESOURCE_IDS, TOOL_PARAMETERS_TAB];

/**
 * 视图表只装载**本页会用到**的那几个（`markRaw` + 模块级建一次）：每次渲染都新建
 * async 组件会让 Vue 反复重建子树（层切换变成整片重挂）。
 */
const RESOURCE_VIEW_COMPONENTS = new Map<ResourceId, Component>(
    TAB_RESOURCE_IDS.map((id) => [
        id,
        // 异步面板在 chunk 下载期若整片空白（无骨架无提示），会与「加载失败」「本层没有内容」
        // 三种情况在视觉上无法区分。这里补一个占位：
        // `delay: 150` 让快加载不闪骨架（Vue 默认 200，收紧一点让慢链路更早给出反馈）。
        markRaw(
            defineAsyncComponent({
                loader: RESOURCE_VIEWS[id],
                loadingComponent: ResourcePaneLoading,
                delay: 150,
            }),
        ),
    ]),
);

const route = useRoute();
const router = useRouter();
const t = useT();
const runtimeT = useRuntimeT();

const workspaceId = computed(() => String(route.params.workspaceId ?? "").trim());

/**
 * 顶部说明默认**折叠**。
 *
 * <p>默认关而不是默认开：用户来这页要做的是管凭据，不是读说明；两条说明的完整内容
 * （含直链）在展开后仍然齐全，所以「折叠」不等于「藏起来」—— 摘要行常驻可见，随时可点开。</p>
 */
const hintsOpen = ref(false);

/**
 * `?resource=` 的唯一解析口径（读与写都走它，避免两处各写一份白名单）。
 *
 * <p>合法值 = **页签集合**（`TAB_RESOURCE_IDS`），不是「有 WORKSPACE 层的资源」——
 * 否则 `?resource=mcp` 会解析出一个不存在的页签（已迁层不渲染任何面板）。</p>
 */
function resourceFromQuery(q: unknown): WorkspaceResourceTab {
    return typeof q === "string" && (TAB_IDS as readonly string[]).includes(q)
        ? (q as WorkspaceResourceTab)
        : TAB_IDS[0];
}

const activeResource = ref<WorkspaceResourceTab>(resourceFromQuery(route.query.resource));

watch(
    () => route.query.resource,
    (q) => {
        const next = resourceFromQuery(q);
        if (next !== activeResource.value) activeResource.value = next;
    },
);

const tabs = computed(() =>
    TAB_IDS.map((id) => ({
        id,
        label:
            id === TOOL_PARAMETERS_TAB
                ? t("resources.toolDescriptors.title")
                : t(resourceDef(id).labelKey),
    })),
);
/** 说明行的资源名与页签同一个派生源：迁走/新增资源时文案自动跟随，不手写清单。 */
const tabNames = computed(() => tabs.value.map((tab) => tab.label).join(" / "));

function selectResource(id: WorkspaceResourceTab) {
    if (id === activeResource.value) return;
    activeResource.value = id;
    // 深链可分享：选中项进 URL（与设置页 `?tab=` 同一手法），刷新/前进后退都能回到同一资源。
    void router.replace({ query: { ...route.query, resource: id } });
}

const activeView = computed(() => {
    if (activeResource.value === TOOL_PARAMETERS_TAB) return null;
    return RESOURCE_VIEW_COMPONENTS.get(activeResource.value);
});

/**
 * 其它层（平台 / 用户）—— **只作只读引用**。取自同一份 `layerRules`（顺序由 `RESOURCE_LAYERS`
 * 决定），因此不会与全局资源页的层 tab 漂开。
 */
const referenceLayers = computed<ResourceLayer[]>(() => {
    if (activeResource.value === TOOL_PARAMETERS_TAB) return [];
    return resourceDef(activeResource.value)
        .layerRules.map((rule) => rule.layer)
        .filter((layer) => layer !== WORKSPACE_LAYER);
});

function layerLabel(id: WorkspaceResourceTab, layer: ResourceLayer): string {
    if (id === TOOL_PARAMETERS_TAB) return "";
    return runtimeT(`resources.layerTab.${id}.${layer}`);
}

function referenceHref(id: WorkspaceResourceTab, layer: ResourceLayer): string {
    if (id === TOOL_PARAMETERS_TAB) return "";
    return `${resourcePath(id)}?layer=${layer}`;
}
</script>

<template>
    <div data-testid="workspace-resources-view" class="flex h-full min-h-0 flex-col">
        <!--
            本页必须有 h1：模板根若是 tablist，读屏「按标题导航」时这一页没有任何锚点
            （成员 / 设置 / 环境三页各有自己的 h1）。
            标题密度按本页体型走：这是占满高度的面板页（不是 6xl 内容页），故用紧凑 header、
            不加描述行；标题字号与另三页一致（text-2xl），保证四页层级一致。
        -->
        <!--
            内容列必须有上限：根 div 只有 flex 时，实测 1920×1080 下 h1 左缘 413.39 / 卡片
            1515.61 宽，而同一批面板在资源区渲染时是 1108 宽（那里由 `ResourcesLayout` 的
            1152 列给出）。同一组件两种宽度不是「面板自己会适配」，而是本页漏了列宽 ——
            兄弟页（设置 / 成员 / 环境 / 自动化任务）各自都有一档 max-w。
            档位取 `max-w-6xl`（1152）：本页主内容与设置页同为**多栏面板**（凭据列表 + 智能体表 +
            页签），不是环境页那种单列键值卡，故与兄弟页同档而不是另立第三档。
            写法照抄 `WorkspaceMembersView.vue:57-58` / `WorkspaceSettingsView.vue:368-372`：
            **边框留在满宽外层、内容列居中**（这样分隔线与页签栏仍横贯整页，只有内容对齐到列）。
        -->
        <header class="shrink-0 border-b border-border">
            <div class="mx-auto w-full max-w-6xl px-6 pt-3 pb-2">
                <h1
                    data-testid="workspace-resources-title"
                    class="text-2xl leading-tight font-semibold tracking-tight"
                >
                    {{ t("workspace.resourcesTitle") }}
                </h1>
            </div>
        </header>
        <!-- 资源切换：本页**固定在本工作区层**，所以这里是「资源」而不是「层」的页签。 -->
        <!--
            页签条只在**多于一个页签**时渲染（与 `ResourceLayerTabs.vue` 同一条规则，各自唯一出处）。
            当前 `tabs` = 本层资源页签 + `tool-parameters`，所以即使只剩 credentials 一个资源，
            也不会出现一条只有一个点不动页签的带（真栈 1920×1080 实测 43px 高、满宽分隔线）。
            资源名由 h1 + 面板自带标题表达；判据在模板层一个长度比较，页签集合变化即自动跟随。
        -->
        <div v-if="tabs.length > 1" class="shrink-0 border-b border-border">
            <div
                class="mx-auto flex w-full max-w-6xl items-center gap-1 px-2 pt-1"
                role="tablist"
                :aria-label="t('workspaceNav.resources')"
            >
                <button
                    v-for="tab in tabs"
                    :key="tab.id"
                    role="tab"
                    :data-testid="`ws-resources-tab-${tab.id}`"
                    :aria-selected="activeResource === tab.id"
                    class="px-4 py-2 text-sm border-b-2 transition-colors"
                    :class="
                        activeResource === tab.id
                            ? 'border-primary text-foreground font-medium'
                            : 'border-transparent text-muted-foreground hover:text-foreground'
                    "
                    @click="selectResource(tab.id)"
                >
                    {{ tab.label }}
                </button>
            </div>
        </div>

        <!--
            **不渲染迁移公告**：已迁层不出现在页签、也不出现在说明条，深链静默回落 ——
            MVP 前不留任何「请到别处」的空壳面。
            这里只有「平台 / 个人层只读引用」：它不是迁移公告，而是本页唯一能到达其它层的
            合法入口（本页钉死工作区层，其它层只可跳转不可编辑）。
        -->
        <!--
            说明条同样收进内容列 —— 外层留分隔线（满宽），内层居中到 1152。
            取 `px-2`（4px 栅格 = 8px）而不是 `px-6`（24px）：条内已有的 `px-4`（16px）仍在
            ⇒ 8 + 16 = 24，与 h1 / 页签 / 面板的左缘严丝合缝。直接把 `px-4` 改成 `px-6` 也能对齐，
            但会把「条的内边距」与「列的边距」揉成一个数，下次调列宽就会连带把条内距改掉。
        -->
        <div v-if="referenceLayers.length > 0" class="shrink-0 border-b border-border">
            <Collapsible
                :open="hintsOpen"
                class="mx-auto w-full max-w-6xl px-2"
                data-testid="ws-resources-hints"
                @update:open="(value: boolean) => (hintsOpen = value)"
            >
                <div class="flex flex-wrap items-center gap-x-3 gap-y-1 px-4 py-2 text-xs">
                    <span class="text-muted-foreground">{{
                        t("resources.resourcesHintSummary", { resources: tabNames })
                    }}</span>
                    <CollapsibleTrigger as-child>
                        <!--
                        触控命中区：`h-6` 在 3.5px 栅格时是 21px，低于 WCAG 2.2 SC 2.5.8 的 24×24。
                        不覆盖高度即回落到 vendor `size="sm"` 的 `h-7` = 28px（4px 栅格；
                        3.5px 时代是 24.5px）——视觉几乎不变，命中区达标。别用 `h-6`/`size-6`
                        当「富余的 24 档」：4px 栅格今天是 24px，恰好压在下限上（零余量）。
                    -->
                        <Button
                            variant="ghost"
                            size="sm"
                            data-testid="ws-resources-hints-toggle"
                            class="gap-1 px-1.5 text-xs text-muted-foreground"
                            :aria-expanded="hintsOpen"
                        >
                            <span aria-hidden="true">?</span>
                            <span>{{
                                hintsOpen
                                    ? t("resources.resourcesHintHide")
                                    : t("resources.resourcesHintShow")
                            }}</span>
                        </Button>
                    </CollapsibleTrigger>
                </div>
                <CollapsibleContent>
                    <!-- 平台 / 用户层：只读引用（不在这里编辑，也不给层切换入口）。 -->
                    <div
                        v-if="referenceLayers.length > 0"
                        class="flex flex-wrap items-center gap-x-3 gap-y-1 px-4 pb-2 text-xs text-muted-foreground"
                    >
                        <span>{{ t("workspace.resourcesRefHint") }}</span>
                        <RouterLink
                            v-for="layer in referenceLayers"
                            :key="layer"
                            :to="referenceHref(activeResource, layer)"
                            :data-testid="`ws-resources-ref-layer-${layer}`"
                            class="text-foreground underline-offset-2 hover:underline"
                        >
                            {{ layerLabel(activeResource, layer) }}
                        </RouterLink>
                    </div>
                </CollapsibleContent>
            </Collapsible>
        </div>

        <div class="min-h-0 flex-1 overflow-y-auto">
            <!--
                面板本身不会自适应列宽 —— 同一批组件在资源区渲染时拿到的是 1108，
                因为那里有 `ResourcesLayout` 的 `px-6 py-6 + max-w-6xl` 列；本页若把面板
                铺满整条路由区（1515.61）⇒ 卡片边框贴到页面最右。这里补上**同一组**内距，
                于是「工作区资源」与「资源区 · 本工作区层」两个入口渲染出的面板是同一宽度。
                注意是**同一组类**（`px-6 py-6`）而不是只加 `max-w`：只加 max-w 会让卡片的
                竖向节奏（上方贴说明条、无上边距）与资源区不一致，视觉上仍是两套。
            -->
            <div class="mx-auto w-full max-w-6xl px-6 py-6">
                <ToolDescriptorsView
                    v-if="activeResource === TOOL_PARAMETERS_TAB"
                    :workspace-id="workspaceId"
                    embedded
                />
                <component
                    v-else
                    :is="activeView"
                    v-if="activeView"
                    :layer="WORKSPACE_LAYER"
                    :workspace-id="workspaceId"
                />
            </div>
        </div>
    </div>
</template>
