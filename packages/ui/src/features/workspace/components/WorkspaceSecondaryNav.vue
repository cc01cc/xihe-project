<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Circle } from "@lucide/vue";
import { useWorkspaceNav } from "../composables/useWorkspaceNav";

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
</script>

<template>
    <nav
        data-testid="workspace-secondary-nav"
        :aria-label="t('workspaceNav.ariaLabel')"
        class="workspace-secondary-nav flex h-8 shrink-0 items-center overflow-x-auto border-b border-border/70 bg-muted/20 px-4"
    >
        <ul class="flex min-w-max items-center gap-1" role="tablist">
            <li v-for="item in items" :key="item.id" role="none">
                <RouterLink
                    :to="item.path"
                    role="tab"
                    :data-testid="`workspace-nav-${item.id}`"
                    :aria-selected="active?.name === item.name"
                    aria-current-value="false"
                    class="workspace-secondary-nav__link inline-flex min-h-7 items-center gap-1.5 rounded-md px-2.5 text-xs font-medium whitespace-nowrap transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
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
        <!--
            task-118（D-1907 rev7）：面板开关簇的挂载点 `#workspace-nav-actions` 已迁到
            `WorkspaceWorkbench.vue` 主列容器页签行的 `#actions` 槽（一级列头右侧）。
            原因：会话页摘掉本导航带后，若挂载点还在这里，`WorkspaceToolbar` 的就绪探测取不到宿主，
            六簇会退回它自己的原地分支（桌面 `md:hidden`）⇒ 桌面会话页的六个面板开关整体消失。
            本带从此只承载**页面导航**（task-38 C1 的另一半），不再有空挂载点。
        -->
    </nav>
</template>

<style scoped>
.workspace-secondary-nav {
    --workspace-secondary-nav-active-background: color-mix(
        in oklab,
        var(--primary) 10%,
        transparent
    );
    --workspace-secondary-nav-active-indicator: var(--primary);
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
    color: var(--foreground);
}

.workspace-secondary-nav__link.is-active::before {
    background-color: var(--workspace-secondary-nav-active-indicator);
}
</style>
