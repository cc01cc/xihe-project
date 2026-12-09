<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import { Menu, X } from "@lucide/vue";
import ResourceNav from "../features/resources/components/ResourceNav.vue";
import ResourceLayerTabs from "../components/resources/ResourceLayerTabs.vue";
import Sheet from "../components/ui/sheet/Sheet.vue";
import SheetClose from "../components/ui/sheet/SheetClose.vue";
import SheetContent from "../components/ui/sheet/SheetContent.vue";
import SheetDescription from "../components/ui/sheet/SheetDescription.vue";
import SheetHeader from "../components/ui/sheet/SheetHeader.vue";
import SheetTitle from "../components/ui/sheet/SheetTitle.vue";
import {
    Breadcrumb,
    BreadcrumbItem,
    BreadcrumbLink,
    BreadcrumbList,
    BreadcrumbPage,
    BreadcrumbSeparator,
} from "../components/ui/breadcrumb";
import { Button } from "../components/ui/button";
import { useMediaQuery } from "@vueuse/core";
import { provideSidebarContext } from "../components/ui/sidebar/utils";
import { useAuthStore } from "../stores/auth";
import { readTabWorkspaceId } from "../lib/workspaceContext";
import {
    isResourceId,
    resolveResourceLayer,
    resourceDef,
    resourceNavGroups,
    resourcePath,
    visibleLayersForResource,
    type ResourceId,
    type ResourceLayer,
} from "../lib/settingsIa";

/**
 * PLAN-0772 M2（设计决策 8）：资源模块独立布局（`/resources/*`）。
 *
 * <p>为什么必须新布局（`task-181` 盘点实测，不是猜）：资源页原来挂在 `/settings` 的子路由上，
 * 层头/层身份来自 `SettingsLayout.vue:144-170` 对 `SettingsLayerHeader` 的渲染；**搬出 `/settings`
 * 就同时丢掉层头**（`git grep -n "SettingsLayerHeader" -- src/views` ⇒ 0 命中）⇒ 本布局自带
 * ①资源左栏 ②面包屑 + 标题 ③层 tab（`ResourceLayerTabs`），三者都在这里装配一次，
 * 页面组件只负责内容。</p>
 *
 * <p>层从哪来（唯一口径）：`?layer=`（大写 wire 值）+ `RESOURCE_DEFS[].layerRules`。
 * 缺省/非法值落到该资源的默认层（`resolveResourceLayer`）——**不给 404**，因为层 tab 是本页
 * 主要交互，手输大小写不该把用户踢到错误页；资源 id 非法才 404（由路由段兜底）。</p>
 */
const route = useRoute();
const router = useRouter();
const { t } = useI18n();
const auth = useAuthStore();

const resourceId = computed<ResourceId | null>(() => {
    const meta = route.meta.resourceId;
    return isResourceId(meta) ? meta : null;
});

const def = computed(() => (resourceId.value ? resourceDef(resourceId.value) : null));
/**
 * 层页签来源 = **可见层**（task-145 / DSD-1511）：已迁到工作区设置的 WORKSPACE 层不再出现在
 * 页签条上，继续用 `layersForResource`（后端实体口径）会把这一层渲染成一张「请到别处」的空壳。
 */
const layers = computed<readonly ResourceLayer[]>(() => {
    // 凭据页已按「归属」列合并三层，不再保留层 tab；其它资源仍走原有可见层矩阵。
    if (!resourceId.value || resourceId.value === "credentials") return [];
    return visibleLayersForResource(resourceId.value);
});
const active = computed<ResourceLayer>(() =>
    resourceId.value ? resolveResourceLayer(resourceId.value, route.query.layer) : "USER",
);
const title = computed(() => (def.value ? t(def.value.labelKey) : ""));
const isResourceDetail = computed(() => String(route.name ?? "").endsWith("-detail"));
const childOwnsPageHeading = computed(
    () =>
        isResourceDetail.value ||
        resourceId.value === "scratchpad" ||
        resourceId.value === "tool-faces" ||
        resourceId.value === "tool-descriptors",
);
/** task-1494：工具组（MCP）的面包屑根是「工具」，其余仍是「资源」。 */
const rootLabelKey = computed(() =>
    resourceId.value && resourceDef(resourceId.value).navGroup === "tools"
        ? "resources.navGroupTools"
        : "resources.breadcrumbRoot",
);
const personalGroupLabelKey = computed(() =>
    resourceId.value && resourceDef(resourceId.value).navGroup === "personal"
        ? "resources.navGroupPersonal"
        : null,
);

const WORKSPACE_ID = computed(() => readTabWorkspaceId());

/**
 * task-341 ②：**资源区落地时必须自己把工作区投影取回来**。
 *
 * <p>`/resources/**` 挂的是本布局、`/settings/**` 挂的是 `SettingsLayout`，**都不是 `AppLayout`** ——
 * 而 `hydrateWorkspace()` 过去只在 `AppLayout.vue:307`（以及 `Sidebar`/`WorkspaceView` 的几处页内调用）
 * 触发。于是从资源区**直接落地**（深链/刷新/书签）时 `GET /workspaces/{id}` 一次都不发，
 * `auth.canWriteWorkspace` 只能落到角色回落：页签上下文若没有 role/ownerId，`workspaceRole` 回落成
 * `EDITOR`（`stores/auth.ts:195-202`）⇒ CP 明说「VIEWER + canWrite=false」，MCP 配置框照样可写
 * （按钮可点、CP 仍拒 = 假可用）。</p>
 *
 * <p>为什么放在**布局**而不是 `App.vue`：App 只在应用启动时挂一次，登录/切换后不会再跑；
 * 布局按每次进入该区挂载，语义是「进资源区就把投影对一次」。`hydrateWorkspace` 自身幂等
 * （store 已有 id + ownerId 时直接返回，不发请求）。</p>
 */
onMounted(() => {
    void auth.hydrateWorkspace();
});

/**
 * 各层为什么不可用 —— 只认两类来源，全部由 `RESOURCE_DEFS` 声明，组件里不许再写死一层一层判断：
 * ①该层按工作区归属但当前没有工作区上下文；②CP 自己守卫的门槛（`capability:instance:admin` /
 * action atom）当前账号不具备。
 *
 * <p>`T2b.3` 删掉了第三类 `pendingBackend`：技能个人层后端已实现（`V156` / `SkillLibraryService`），
 * 而它的读面**不挂原子**（P-189-3）⇒ 「后端未实现」这条门已无任何资源命中，留着就是给下一个读者
 * 一个能把 tab 误置灰的开关。</p>
 */
const disabledReason = computed<Partial<Record<ResourceLayer, string>>>(() => {
    const out: Partial<Record<ResourceLayer, string>> = {};
    if (!resourceId.value) return out;
    for (const rule of resourceDef(resourceId.value).layerRules) {
        // PLAN-0772 M2 / Lead 2026-11-12 裁定 c：**当前层**的不可用理由由页面正文承担（技能个人层/无工作区
        // 上下文都各有自己的说明卡）—— 页头再列一遍就是同一句话说两遍。所以理由只给"非当前层"的 tab：
        // 用户看到「这一层置灰」时立刻知道原因，进到那层后又只从正文读一次。
        if (rule.layer === active.value) continue;
        if (rule.needsWorkspace && !WORKSPACE_ID.value) {
            out[rule.layer] = t("resources.reasonNoWorkspace");
            continue;
        }
        const requires = rule.requires;
        if (!requires) continue;
        const denied =
            "capability" in requires
                ? !auth.hasInstanceAdminCapability
                : !auth.hasInstanceAtom(requires.atom);
        if (denied) out[rule.layer] = t("resources.reasonCapability");
    }
    return out;
});

const navItems = computed(() => resourceNavGroups());

function selectLayer(layer: ResourceLayer) {
    if (!resourceId.value) return;
    // 写回 URL（决策 9）：每个层 tab 都是可分享的深链（`/resources/skills?layer=WORKSPACE`）。
    void router.push({
        path: resourcePath(resourceId.value),
        query: { ...route.query, layer },
    });
}

const drawerOpen = ref(false);

/**
 * vendor `SidebarMenuButton` 在 setup 里直接 `useSidebar()`（reka `createContext` 无 fallback）⇒
 * 任何用到 `SidebarMenuButton`（资源左栏 `ResourceNav` 也走它）的布局都**必须**提供 context。这里手工 provide（与 `SettingsSidebar.vue:118`
 * 同一手法），**不挂第二个 `SidebarProvider`** —— 它自带 ⌘B 监听与宽度副作用，设置区已经吃过一次亏
 * （`SettingsSidebar.vue:66-76` 的逐条实证）。本布局的宽度口径只有一个：`--resources-sidebar-width`。
 */
const sidebarOpen = ref(true);
const sidebarOpenMobile = ref(false);
const isMobile = useMediaQuery("(max-width: 1023px)");
provideSidebarContext({
    state: computed(() => (sidebarOpen.value ? "expanded" : "collapsed")),
    open: sidebarOpen,
    setOpen: (value: boolean) => {
        sidebarOpen.value = value;
    },
    isMobile,
    openMobile: sidebarOpenMobile,
    setOpenMobile: (value: boolean) => {
        sidebarOpenMobile.value = value;
    },
    toggleSidebar: () => {
        sidebarOpen.value = !sidebarOpen.value;
    },
});
watch(
    () => route.fullPath,
    () => {
        drawerOpen.value = false;
    },
);
</script>

<template>
    <div
        class="flex h-full min-h-0 bg-background text-foreground"
        :style="{
            '--resources-sidebar-width': '300px',
            '--sidebar-width': 'var(--resources-sidebar-width)',
        }"
    >
        <aside
            data-testid="resources-sidebar-scope"
            :aria-label="t('resources.navScopeLabel')"
            data-variant="sidebar"
            data-collapsible="offcanvas"
            data-state="expanded"
            class="hidden shrink-0 border-r lg:block"
            :style="{ width: 'var(--resources-sidebar-width)' }"
        >
            <div class="sticky top-0 h-full overflow-y-auto">
                <!--
                    task-1132 / F6+A-08：此前这里先渲染一枚「资源」标题，紧接着
                    `ResourceNav` 又渲染「资源 4」组标签 ⇒ 同一栏两行写着同一个词。
                    导航组标签本身已带计数，删掉外层重复标题即可，不新增第二套名字。
                -->
                <ResourceNav
                    group-label-key="resources.navGroup"
                    :items="navItems"
                    :active-id="resourceId ?? undefined"
                />
            </div>
        </aside>

        <!--
            task-1845：资源区移动抽屉必须复用 vendor Sheet（reka Dialog + FocusScope），
            不再手写 `role=dialog`。行为由原语保证：打开后焦点进入、Tab 锁定、Esc 关闭、
            关闭后回到触发按钮，弹层之外同时从可访问树中隐藏。
        -->
        <Sheet :open="drawerOpen" @update:open="(open: boolean) => (drawerOpen = open)">
            <SheetContent
                side="left"
                :show-close-button="false"
                data-testid="resources-drawer"
                data-variant="sheet"
                data-collapsible="offcanvas"
                class="w-72 gap-0 p-0 lg:hidden"
                :style="{ width: '18rem' }"
            >
                <SheetHeader
                    class="flex flex-row items-center justify-between space-y-0 border-b px-3 py-2"
                >
                    <SheetTitle class="text-sm font-medium">
                        {{ t("resources.navScopeLabel") }}
                    </SheetTitle>
                    <SheetDescription class="sr-only">
                        {{ t("resources.navScopeLabel") }}
                    </SheetDescription>
                    <SheetClose as-child>
                        <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            class="text-muted-foreground"
                            :aria-label="t('settings.ia.closeMenu')"
                        >
                            <X class="size-4" />
                        </Button>
                    </SheetClose>
                </SheetHeader>
                <div class="min-h-0 flex-1 overflow-y-auto">
                    <ResourceNav
                        group-label-key="resources.navGroup"
                        :items="navItems"
                        :active-id="resourceId ?? undefined"
                    />
                </div>
            </SheetContent>
        </Sheet>

        <div class="flex min-h-0 min-w-0 flex-1 flex-col">
            <header
                data-testid="resources-header"
                :aria-label="t('resources.headerLabel')"
                class="sticky top-0 z-10 border-b bg-background/95 backdrop-blur"
            >
                <div class="mx-auto w-full max-w-6xl px-6 pt-3 pb-3">
                    <h1
                        v-if="!childOwnsPageHeading"
                        class="sr-only"
                        data-testid="resources-page-title"
                    >
                        {{ t("resources.navGroup") }}
                    </h1>
                    <div class="flex items-center gap-2 lg:hidden">
                        <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            data-testid="resources-drawer-toggle"
                            class="min-h-11 gap-1 text-muted-foreground"
                            :aria-expanded="drawerOpen"
                            :aria-label="`${t('common.openNavigation')}: ${t('resources.navGroup')}`"
                            @click="drawerOpen = true"
                        >
                            <Menu class="size-4" aria-hidden="true" />
                            {{ t("resources.navScopeLabel") }}
                        </Button>
                    </div>
                    <Breadcrumb
                        data-testid="resources-breadcrumb"
                        :aria-label="t('resources.breadcrumbLabel')"
                        class="text-muted-foreground"
                    >
                        <BreadcrumbList class="gap-1 text-xs">
                            <BreadcrumbItem>
                                <BreadcrumbLink
                                    as-child
                                    class="underline-offset-4 hover:text-foreground hover:underline"
                                >
                                    <router-link
                                        :to="
                                            resourcePath(
                                                (resourceId ?? 'credentials') as ResourceId,
                                            )
                                        "
                                    >
                                        {{ t(rootLabelKey) }}
                                    </router-link>
                                </BreadcrumbLink>
                            </BreadcrumbItem>
                            <template v-if="personalGroupLabelKey">
                                <BreadcrumbSeparator class="text-border [&>svg]:size-3" />
                                <BreadcrumbItem>
                                    <span class="text-muted-foreground">
                                        {{ t(personalGroupLabelKey) }}
                                    </span>
                                </BreadcrumbItem>
                            </template>
                            <BreadcrumbSeparator class="text-border [&>svg]:size-3" />
                            <BreadcrumbItem>
                                <BreadcrumbPage class="font-medium">{{ title }}</BreadcrumbPage>
                            </BreadcrumbItem>
                        </BreadcrumbList>
                    </Breadcrumb>
                    <!--
                        PLAN-0772 M2 / Lead 裁定（双标题）：这里**不再渲染 h1**。

                        资源页的标题已由各面板自带（`CredentialsPanel` 等的 `settings-page-title`、
                        缺口页/未接线页自己的 h2）—— 布局再放一个 h1 会让同一屏出现两个同级标题，
                        读屏会把同一个名字念两遍，aria 结构也自相矛盾。面包屑保留（它不是标题，
                        承担的是"我在哪一层"的定位），页名由面包屑末级 + 面板标题共同表达。
                    -->
                    <!--
                        task-162：这里此前是 `<div v-if="layers.length" class="mt-3">` 包住组件
                        ——「0 层不渲染」是**条自己**的规则，写在包装层就成了第二处条件，
                        且与组件里那条（`layers.length > 1`）口径不一致，才会让 mcp 的单层页签渲染出来。
                        现在整条判据只在 `ResourceLayerTabs.vue` 一处；包装层删除，`mt-3` 移进组件根节点。
                    -->
                    <ResourceLayerTabs
                        :resource-id="(resourceId ?? 'credentials') as ResourceId"
                        :layers="layers"
                        :active="active"
                        :disabled-reason="disabledReason"
                        @select="selectLayer"
                    />
                </div>
            </header>

            <!-- task-22（task-34 改白残项）：内容列自己带白底（bg-card）。此前无背景类 ⇒ 透出
                 root 的 --background oklch(0.97 0 0) 浅灰；与 SettingsLayout.vue:227 同形态。 -->
            <main
                id="main-content"
                tabindex="-1"
                class="mx-auto min-h-0 w-full max-w-6xl flex-1 overflow-y-auto bg-card px-6 py-6"
            >
                <router-view />
            </main>
        </div>
    </div>
</template>
