<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { useMediaQuery } from "@vueuse/core";
import { ChevronDown, ChevronRight, Circle } from "@lucide/vue";
import { useRouter } from "vue-router";
import { useWorkspaceNav } from "../composables/useWorkspaceNav";
import {
    DropdownMenu,
    DropdownMenuContent,
    DropdownMenuItem,
    DropdownMenuTrigger,
} from "../../../components/ui/dropdown-menu";

/**
 * 工作区内部**一行导航**（PLAN-0773 `M4-4` / `task-190`；task-160 / S2a 收成一行）。
 *
 * <p><b>清单从哪来</b>：`useWorkspaceNav()` 从路由表派生（路由 `meta.workspacePage`），
 * 本组件**不持有任何页面清单**——加一页只需在路由表上加一条带 meta 的记录，导航自动跟上。</p>
 *
 * <p><b>task-160 改了什么（D-1527 ②③）</b>：</p>
 * <ul>
 *   <li>面包屑整段搬进底部状态栏（`WorkspaceStatusBar.vue`），这里只剩导航项；
 *       搬走的理由见设计 `internal/A03-xihe/docs/workspace-shell-refresh-design.md` §3.2。</li>
 *   <li>单行化：去掉 `flex-wrap` 与 `justify-between`（面包屑走后不再需要左右两栏），
 *       高度钉 `h-8`（8 × `--spacing` 4 = **32 px**；`D-1842` 前 3.5px 栅格时代曾是 28 px。与 `packages/ui/AGENTS.md`
 *       的 spacing 轴口径一致）。</li>
 *   <li>**去掉 `aria-current="page"`**：面包屑末段的 `BreadcrumbPage` 自带它，一页只能有一个
 *       「当前页」。导航项是 `role="tab"` + `aria-selected`，那是对 tablist 的正确语义，不需要再叠 aria-current。</li>
 *   <li>**用户裁定：导航行不是浮窗**（「导航行不应该是浮窗，导航行只是提供了快捷键」）。
 *       现状（`[源码]` 2026-11-15 核对）本组件是流内的普通 `<nav>`，**没有** sticky/fixed/absolute ——
 *       任何人后来想加定位都必须先改这条裁定，不要顺手加 `sticky`。</li>
 * </ul>
 *
 * <p><b>高度链</b>：本组件是壳层的第一条 chrome，占自己的高度；剩余高度由
 * `WorkspaceShell` 的 `min-h-0 flex-1` 交给路由页 —— 这里不写固定像素高度，也不改外层 viewport 的滚动语义。</p>
 */
const { t } = useI18n();
const { items, active } = useWorkspaceNav();
const router = useRouter();
/**
 * 390px：细箭头 + 横滚条不可发现、不可触达；移动断点改用可聚焦的「更多页面」菜单。
 * 桌面继续沿用既有滚动箭头语义（task-1897 已提交的 A2 导航不改）。
 */
const isMobile = useMediaQuery("(max-width: 767px)");
const nav = ref<HTMLElement | null>(null);
const canScrollBack = ref(false);
const canScrollForward = ref(false);

function goTo(path: string) {
    void router.push(path);
}

function measureOverflow() {
    const el = nav.value;
    if (el === null) return;
    canScrollBack.value = el.scrollLeft > 1;
    canScrollForward.value = el.scrollLeft + el.clientWidth < el.scrollWidth - 1;
}

function scrollForward() {
    const el = nav.value;
    if (el === null) return;
    const delta = Math.max(160, el.clientWidth - 48);
    if (typeof el.scrollBy === "function") {
        el.scrollBy({ left: delta, behavior: "smooth" });
    } else {
        el.scrollLeft += delta;
    }
    measureOverflow();
}

function scrollBack() {
    const el = nav.value;
    if (el === null) return;
    const delta = Math.max(160, el.clientWidth - 48);
    if (typeof el.scrollBy === "function") {
        el.scrollBy({ left: -delta, behavior: "smooth" });
    } else {
        el.scrollLeft -= delta;
    }
    measureOverflow();
}

let resizeObserver: ResizeObserver | null = null;
onMounted(() => {
    window.addEventListener("resize", measureOverflow);
    measureOverflow();
    if (nav.value !== null && typeof ResizeObserver !== "undefined") {
        resizeObserver = new ResizeObserver(() => measureOverflow());
        resizeObserver.observe(nav.value);
    }
});
onBeforeUnmount(() => {
    window.removeEventListener("resize", measureOverflow);
    resizeObserver?.disconnect();
});
</script>

<template>
    <div
        class="relative flex h-8 min-w-0 shrink-0 items-center border-b border-border/70 bg-muted/20"
        data-testid="workspace-secondary-nav-shell"
    >
        <!-- 移动端：可聚焦、可点击、可键盘操作的「更多页面」，代替只靠细箭头/滚动条。 -->
        <DropdownMenu v-if="isMobile">
            <DropdownMenuTrigger as-child>
                <button
                    type="button"
                    data-testid="workspace-secondary-nav-more-pages"
                    class="inline-flex h-7 min-w-0 items-center gap-1 rounded-md px-2 text-xs font-medium text-foreground/80 transition-colors hover:bg-muted focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    :aria-label="t('workspaceNav.morePages')"
                    :title="t('workspaceNav.morePages')"
                >
                    <ChevronDown class="size-3.5 shrink-0" aria-hidden="true" />
                    <span class="truncate">{{
                        active ? t(active.labelKey) : t("workspaceNav.morePages")
                    }}</span>
                </button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="start" class="w-56 p-1.5">
                <DropdownMenuItem
                    v-for="item in items"
                    :key="item.id"
                    :data-testid="`workspace-secondary-nav-item-${item.id}`"
                    :data-active="active?.name === item.name ? 'true' : undefined"
                    :aria-current="active?.name === item.name ? 'page' : undefined"
                    class="gap-2 rounded-lg px-2 py-1.5"
                    @select="goTo(item.path)"
                >
                    <component
                        :is="item.icon ?? Circle"
                        class="size-4 shrink-0 text-muted-foreground"
                        aria-hidden="true"
                    />
                    <span class="min-w-0 flex-1 truncate">{{ t(item.labelKey) }}</span>
                    <span v-if="active?.name === item.name" class="text-xs text-muted-foreground">
                        {{ t("workspaceNav.currentPage") }}
                    </span>
                </DropdownMenuItem>
            </DropdownMenuContent>
        </DropdownMenu>
        <div v-else class="relative flex min-w-0 flex-1 items-center">
            <button
                v-if="canScrollBack && !isMobile"
                type="button"
                data-testid="workspace-secondary-nav-back"
                class="absolute left-0 z-10 inline-flex h-7 w-6 items-center justify-center rounded-r bg-linear-to-r from-background via-background/80 to-transparent text-muted-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                :aria-label="t('workspaceNav.scrollBack')"
                @click="scrollBack"
            >
                <ChevronRight class="size-3.5 rotate-180" aria-hidden="true" />
            </button>
            <nav
                ref="nav"
                data-testid="workspace-secondary-nav"
                :aria-label="t('workspaceNav.ariaLabel')"
                class="workspace-secondary-nav flex h-8 min-w-0 flex-1 shrink-0 items-center overflow-x-auto px-4 scroll-smooth"
                @scroll.passive="measureOverflow"
            >
                <ul class="flex min-w-max items-center gap-1" role="tablist">
                    <li v-for="item in items" :key="item.id" role="none">
                        <RouterLink
                            :to="item.path"
                            role="tab"
                            :data-testid="`workspace-nav-${item.id}`"
                            :aria-selected="active?.name === item.name"
                            aria-current-value="false"
                            class="workspace-secondary-nav__link inline-flex min-h-7 shrink-0 items-center gap-1.5 rounded-md px-2.5 text-xs font-medium whitespace-nowrap transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                            :class="{ 'is-active': active?.name === item.name }"
                        >
                            <component
                                :is="item.icon ?? Circle"
                                class="inline-block size-3.5 shrink-0 align-middle"
                                aria-hidden="true"
                            />
                            {{ t(item.labelKey) }}
                        </RouterLink>
                    </li>
                </ul>
            </nav>
            <button
                v-if="canScrollForward && !isMobile"
                type="button"
                data-testid="workspace-secondary-nav-more"
                class="absolute right-0 z-20 inline-flex h-7 w-7 items-center justify-center rounded-l bg-linear-to-l from-background via-background/80 to-transparent text-muted-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                :aria-label="t('workspaceNav.scrollForward')"
                :title="t('workspaceNav.scrollForward')"
                @click="scrollForward"
            >
                <ChevronRight class="size-3.5" aria-hidden="true" />
            </button>
            <span
                v-if="canScrollForward && !isMobile"
                data-testid="workspace-secondary-nav-fade-end"
                class="pointer-events-none absolute right-0 top-0 z-10 h-full w-10 bg-linear-to-l from-background to-transparent"
                aria-hidden="true"
            />
        </div>
        <!--
            task-118（D-1907 rev7）：面板开关簇的挂载点 `#workspace-nav-actions` 已迁到
            `WorkspaceWorkbench.vue` 主列容器页签行的 `#actions` 槽（一级列头右侧）。
            原因：会话页摘掉本导航带后，若挂载点还在这里，`WorkspaceToolbar` 的就绪探测取不到宿主，
            六簇会退回它自己的原地分支（桌面 `md:hidden`）⇒ 桌面会话页的六个面板开关整体消失。
            本带从此只承载**页面导航**（task-38 C1 的另一半），不再有空挂载点。
        -->
    </div>
</template>

<style scoped>
.workspace-secondary-nav {
    --workspace-secondary-nav-active-background: var(--selected-bg);
    --workspace-secondary-nav-active-indicator: var(--selected-indicator);
}

.workspace-secondary-nav__link {
    position: relative;
    color: var(--muted-foreground);
}

.workspace-secondary-nav__link::before {
    position: absolute;
    inset-block: 4px;
    left: 0;
    width: 2px;
    border-radius: 9999px;
    background-color: transparent;
    content: "";
}

.workspace-secondary-nav__link:hover {
    background-color: color-mix(in oklab, var(--muted) 65%, transparent);
    color: var(--foreground);
}

.workspace-secondary-nav__link.is-active {
    background-color: var(--workspace-secondary-nav-active-background);
    color: var(--selected-fg);
}

.workspace-secondary-nav__link.is-active::before {
    background-color: var(--workspace-secondary-nav-active-indicator);
}
</style>
