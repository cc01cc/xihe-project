<script setup lang="ts">
import { computed, ref } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { LogOut, PanelLeftClose, PanelLeftOpen } from "@lucide/vue";
import { useAuthStore } from "../../stores/auth";
import {
    GLOBAL_RAIL_STORAGE_KEY,
    GLOBAL_RAIL_OPEN_WIDTH_DEFAULT,
    GLOBAL_RAIL_OPEN_WIDTH_MAX,
    GLOBAL_RAIL_OPEN_WIDTH_MIN,
    useGlobalRailState,
} from "./globalRailState";
import {
    GLOBAL_MODULES,
    WORKBENCH_PATH,
    moduleForPath,
    type GlobalModuleId,
} from "../../lib/globalModules";
import { navigateToWorkspacePicker } from "../../lib/workspacePickerNavigation";
import {
    Sidebar,
    SidebarContent,
    SidebarFooter,
    SidebarGroup,
    SidebarGroupContent,
    SidebarMenu,
    SidebarMenuButton,
    SidebarMenuItem,
    SidebarProvider,
    SidebarRail,
    SidebarSeparator,
} from "../ui/sidebar";
import GlobalRailModule from "./GlobalRailModule.vue";
import {
    AlertDialog,
    AlertDialogAction,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
} from "../ui/alert-dialog";

/**
 * PLAN-0762 T2.1/T2.3 —— 全局导航条（GlobalRail，DEV-010 §10.1 的唯一正名）。
 *
 * <p>主区只留三个模块：工作台（D-924 命名修正：模块名是「工作台」，工作区只是工作台模块内
 * 的对象，不是模块名）、资源、设置。D-933：「管理」按钮直接移除、不设替代入口 ——
 * config-locks/presets 本就是设置区安全组的 ADMIN-only 条目；「设置」在 footer、登出上方。</p>
 *
 * <p><b>双态（task-189 / BL-584 / D-896）</b>：56px 图标栏 ↔ 图标+文字宽栏。**必须有可见的
 * 切换控件**（`global-rail-toggle`：`aria-expanded` + `aria-label` + 键盘可达）—— 只靠
 * `SidebarRail` 的悬停与 ⌘/Ctrl+B 能切，但**没有可见入口**，这正是用户反复说「导航栏仍然
 * 不可展开」的原因。折叠态与展开态宽度**分开存**在同一份状态对象里（`{ open, width }`）：
 * 收起不改宽度、展开回原宽（PLAN-0582 的同一条纪律）。</p>
 *
 * <p><b>为什么状态键不是 `xihe-layout-global`</b>：那个键的 `navOpen` / `navWidth` 是**工作区
 * 内部 NavPanel** 的几何（`composables/useWorkspaceLayout.ts` 顶部 S2 注记明说「全局条的双态
 * 与这里拥有的 navOpen / navWidth 不是同一条状态」）⇒ 写进去会让「收起全局条」顺带收起工作区
 * 导航面板。两个不同的 UI 对象共用一颗开关，那是回归不是复用。故本组件用独立键
 * `xihe-global-rail` = `{ open, width }`（一个对象、两种宽度分开存，不设第二份布尔状态）。</p>
 *
 * <p><b>没有子项下拉（task-1443）</b>：用户 2026-11-28 裁定「子项箭头没意义，设置也一样」，
 * rail 的每个模块行直接导航到落地页，模块内子面在模块页里自己选。菜单内容仍由 SSOT 派生
 * （`lib/globalModules.ts` 投影 `settingsIa.ts`），只是不再在 rail 上渲染。</p>
 *
 */
const { t } = useI18n();
const router = useRouter();
const route = useRoute();
const auth = useAuthStore();

/** 旧键（布尔形态，task-64 起使用）：一次性迁移后清除，避免同一语义两个键并存。 */
const LEGACY_RAIL_OPEN_KEY = "xihe-global-rail-open";

/**
 * task-1513：状态引用由 `globalRailState` 的模块级单例提供 —— 全局条折叠后，
 * 工作台左面板要从**同一份** `open` 派生收起，不能两边各读一份 localStorage。
 * 折叠态宽度仍由 vendor 的 `--sidebar-width-icon`（3.5rem = 56px）决定。
 */
const railState = useGlobalRailState();

/**
 * 旧布尔键迁移（task-189）：只在「没有新键且旧键为 true」时生效一次，随后清掉旧键。
 * 不清掉的话，用户下次收起再刷新会被旧键顶回去 —— 两个键写同一语义时，迟到的那份赢。
 */
function migrateLegacyRailKey() {
    try {
        const storage = globalThis.localStorage;
        if (!storage) return;
        if (storage.getItem(GLOBAL_RAIL_STORAGE_KEY)) {
            storage.removeItem(LEGACY_RAIL_OPEN_KEY);
            return;
        }
        if (storage.getItem(LEGACY_RAIL_OPEN_KEY) === "true") {
            railState.value = { ...railState.value, open: true };
        }
        storage.removeItem(LEGACY_RAIL_OPEN_KEY);
    } catch {
        // localStorage 被禁用（隐私模式）时保持默认折叠态：不影响导航可用性。
    }
}
migrateLegacyRailKey();

const railOpen = computed({
    get: () => railState.value.open,
    set: (value: boolean) => {
        railState.value = { ...railState.value, open: value };
    },
});
/** task-1451：设置模块整页滚动时，rail 固定视口高度并 sticky，不随文档滚走。 */
const isSettingsModule = computed(() => moduleForPath(route.path ?? "")?.id === "settings");

const railWidthCss = computed(() => {
    const raw = Number.isFinite(railState.value.width)
        ? railState.value.width
        : GLOBAL_RAIL_OPEN_WIDTH_DEFAULT;
    const clamped = Math.min(GLOBAL_RAIL_OPEN_WIDTH_MAX, Math.max(GLOBAL_RAIL_OPEN_WIDTH_MIN, raw));
    return `${clamped}px`;
});

/**
 * 当前路由归哪个模块 —— **问 `moduleForPath`，不在组件里再比一遍前缀**（task-34）。
 *
 * <p>为什么不能比 `module.basePath`：工作台模块的入口搬到 `/workbench` 后，容器页
 * （`/workbench/:id/**`）的归属由 `moduleForPath` 的 basePath 兜底；组件自己比 basePath 会
 * 让"进了工作区 rail 一个都不亮"。归属判据只许有一处。</p>
 */
function isModuleActive(moduleId: GlobalModuleId) {
    return moduleForPath(route.path ?? "")?.id === moduleId;
}

/**
 * 工作台模块内的侧栏自己承担「收起导航面板 · 会话面板」；它同时也会写全局 rail 的
 * 展开/收起（`Sidebar#toggleSidebar` 只翻 `navOpen`，`AppLayout` 再把渲染态翻成 rail
 * 折叠，展开侧栏时 `Sidebar#expandSidebar` 先开 rail）。因此工作台里再放一个全局导航
 * 收起键，等于同一动作的第二个入口 —— 判据是 `workbenchModule` 而不是路径字面量，
 * 与 rail 的激活态共用 `moduleForPath`。
 */
const workbenchModule = computed(() => isModuleActive("workbench"));

function navigate(path: string) {
    if (path === WORKBENCH_PATH) {
        navigateToWorkspacePicker(router);
        return;
    }
    void router.push(path);
}

/**
 * task-1434：退出登录是**不可撤销**动作（未发送草稿、页面内状态随登出丢失），
 * 所以两处入口（本组件与 Sidebar 的移动端底部）都先走确认弹窗，确认后才真正登出。
 * 卡片判据：取消 ⇒ 原地不动、不产生登出请求；退出 ⇒ 清 token 并跳 `/login`。
 */
const logoutConfirmOpen = ref(false);

function requestLogout() {
    logoutConfirmOpen.value = true;
}

function handleLogout() {
    logoutConfirmOpen.value = false;
    auth.logout();
    void router.push("/login");
}

const contentModules = computed(() =>
    GLOBAL_MODULES.filter((module) => module.id !== "settings" && module.id !== "notifications"),
);
const footerModules = computed(() =>
    GLOBAL_MODULES.filter((module) => module.id === "notifications" || module.id === "settings"),
);

// task-11（D-1220 ③ 部分回退）：工作区面板组已从 rail 移除 —— 定时任务改为**实例级模块**
// （`lib/globalModules.ts` 的第五个模块 + 顶层 `/scheduled-tasks` 页），入口不再随工作区上下文
// 出现/消失。所以这里不再派生 `useWorkspaceNav`、不再有 `railPanels`/`railWorkspaceId`，
// 也不再有 `global-rail-panel-*` testid 前缀（判据同时收窄到「rail 只渲染模块」）。
</script>

<template>
    <SidebarProvider
        v-model:open="railOpen"
        :class="[
            'w-auto shrink-0',
            isSettingsModule ? 'sticky top-0 h-svh self-start' : 'h-full min-h-0',
        ]"
        :style="{ '--sidebar-width': railWidthCss, '--sidebar-width-icon': '3.5rem' }"
    >
        <Sidebar
            collapsible="icon"
            data-testid="global-rail"
            class="border-r border-sidebar-border"
            role="navigation"
            :aria-label="t('common.globalNav')"
        >
            <!--
                task-84（D-1869① · WCAG 2.4.1 bypass blocks）：跳过链接是文档里**第一个可聚焦元素**，
                所以放在 Sidebar 的第一个子节点 —— rail 在 App.vue 里排在 ModuleStage 之前 ⇒ DOM 序即文档序。

                为什么是 native <a href="#main-content">：W3C 技术 G1 原文要求「Activating the link **sets focus**
                beyond the other content to the main content」—— 手搓 JS scrollIntoView 只滚动不移动焦点，不满足；
                目标 <main> 因此带 id="main-content" + tabindex="-1"（无 tabindex 的元素不可聚焦，焦点落不进去）。
                sr-only / focus:not-sr-only 是 Tailwind 既有工具类，未新增样式令牌：G1 明写「只在有焦点时可见」
                也可以满足 2.4.1（原文：links that are visible only when they have focus can meet this SC）。

                role="navigation" + aria-label 挂在 <Sidebar> 上（Vue 属性透传落到 vendor 根 div）：
                rail 承载 GLOBAL_MODULES 模块链接（主导航），APG 对 complementary 的定义要求「与 main 内容相关」，
                并明写「not related to the main content ⇒ 用更通用角色」⇒ 本面取 navigation 不取 aside，
                且只挂这一个角色。
            -->
            <a
                href="#main-content"
                data-testid="skip-to-main"
                class="sr-only focus:not-sr-only focus:absolute focus:left-3 focus:top-3 focus:z-50 focus:rounded-md focus:bg-background focus:px-3 focus:py-2 focus:text-sm focus:shadow-md"
                >{{ t("common.skipToMain") }}</a
            >

            <!--
                task-64 · 左上角 logo 槽位（形态由用户 2026-11-12 定：rail 顶部、28×28 方片、黑底白字 XH，暗色自动反转）。

                几何（4px 栅格 = Tailwind 默认 `--spacing`，D-1842 起）：
                  `size-8` = 8 × 4 = 32px；`my-2` = 2 × 4 = 8px（上下各一）
                  槽位块高 = 8 + 32 + 8 = 48 ⇒ 下方分组的 `p-3`(12) 把首个按钮推到 y = 48 + 12 = 60
                  （纵向仍与 logo 槽位同一节奏：槽位块高 + 分组内距 = 首个按钮的 y）
                  注：D-1842 之前是 3.5px 步进 ⇒ 7 + 28 + 7 = 42、p-4(14) ⇒ y = 56。
                  两个数各自都对，**不可混乘**（用 4px 的 p-4=16 配 3.5px 的 size-8=28 就是错的读法）。
                水平（task-224）：**两态同 x 才是判据，居中不是**。
                  改前写的是 `self-center` —— 它只对**折起态**成立（56px 栏 ⇒ (56 − 28) / 2 = 14 每侧，
                  那是 28px logo / 3.5px 栅格时代的数）；展开态栏宽 192px，「居中于当前宽度」= (192 − 28) / 2
                  = 82 ⇒ logo 相对折起态右移 68px。判据只算了折起态就宣布「天然居中」= 判据只覆盖一半状态
                  （用户 2026-11-13 看截图直述「展开后 logo 不该移动」）。
                  现在固定左内距：`ml-3.5` = 3.5 个单位 × `--spacing`。4px 栅格（D-1842 起）⇒ **14px**
                  （3.5px 栅格时代同一行代码是 12.25px —— 值变了但**判据没变**：判据是「两态同 x」，
                  固定内距天然满足，不依赖栏宽）。
                  与图标列的关系（有意，非缺陷）：折起态图标列左缘 = `p-3` = 12px，logo 在 14px ⇒ 差 2px。
                  这与 3.5px 时代的 1.75px 偏移同量级，**不是被判据锚定的像素**；若将来要求逐像素对齐，
                  改 `ml-3`（=12px）并同步 GlobalRail.spec.ts 的类断言。
                  配 `self-start`：交叉轴对齐不再参与水平定位（父级是 flex 列，`self-*` 管交叉轴）。

                  实测（`[实测]` ui-2，真浏览器 1920×1080，钉 `ede53f115`；选择器
                  `[data-testid="global-rail"] [data-testid="global-rail-logo"]`）：
                    rail 宽 56 → 192；logo `getBoundingClientRect().x` **12.25 → 12.25（Δ = 0）**；
                    `computed marginLeft` 两态均 12.25px ⇒ **判据成立**（同 x，且与居中位差 1.75px 是刻意的、
                    不可见的；判据是「两态同 x」，不是「等于居中位」）。
                  反证（同构建内运行时把类换回 `self-center`，不改仓库/不渲染旧版）：展开态 x = **81.5**，
                  相对 12.25 差 **+69.25px**；几何推算 (192 − 28) / 2 − (56 − 28) / 2 = **68px**
                  （**推算值，与实测 69.25 不同源，别混写成一个数**：推算取 rail 外框宽，
                  `self-center` 实际居中在内容盒）。
                  **注（D-1842 起）**：上面 12.25 / 1.75 / 69.25 都是 3.5px 栅格时代钉在 `ede53f115` 的读数，
                  保留作反证依据，**不是现值**。现值：`ml-3.5` = 14px ⇒ 两态 x 均 14（Δ 仍 0）；
                  居中位差与反证量只由栏宽和 logo 尺寸决定，判据（两态同 x）不受 `--spacing` 影响。

                配色为什么用 token 而不是 #000/#fff（`[源码]` styles/themes/color-shadcn-neutral.css）：
                  亮色 `--primary: oklch(0.205 0 0)`（近黑）/ `--primary-foreground: oklch(0.985 0 0)`（近白）
                  暗色 `--primary: oklch(0.922 0 0)`（近白）/ `--primary-foreground: oklch(0.205 0 0)`（近黑）
                ⇒ `bg-primary text-primary-foreground` 天然就是「亮色黑底白字 / 暗色白底黑字」，无需 dark 分支。

                不可点击（用户没要求可点）：`pointer-events-none` + 无 hover 态。
                `aria-hidden`：这里只是品牌占位/装饰；将来换真 logo 时必须连 aria 一起换
                （纯展示用 `role=img aria-label`；可点回首页则改 `<a>` 并补 `focus-visible` 环）。
            -->
            <div
                data-testid="global-rail-logo"
                aria-hidden="true"
                class="pointer-events-none my-2 flex size-8 shrink-0 items-center justify-center self-start ml-3.5 bg-primary text-primary-foreground select-none"
            >
                <span class="text-xs leading-none font-semibold tracking-tight">XH</span>
            </div>
            <SidebarContent>
                <!--
                    task-50 B2：折起态（icon 栏）内距必须与 56px 栏宽**逐像素闭合**。
                    栏宽是 `--sidebar-width-icon: 3.5rem` = **56px 字面值**（见上方 Provider 的 :style，
                    不由 `--spacing` 推导）；按钮是 vendor `size-8!` = 8 步。于是内距只能是
                    一条等式：`2 × 内距 + size-8 = 56`。
                    - 4px 栅格（现状，D-1842 已把 `--spacing` 恢复默认）：size-8 = 32 ⇒ 内距 = 12 = `p-3`。
                    - vendor 的 `p-2` 是给 48px 默认栏（`SIDEBAR_WIDTH_ICON` 3rem）设计的常量，
                      我们覆盖成 56px 后「宽度」与「内距」各自看着合理、相乘才错，所以不能直接用 p-2。
                    D-1842 之前这里是 `p-4`：那是按 3.5px 步进算的 14 + 28 + 14 = 56（同样闭合），
                    间距回 4px 后 `p-4` = 16 而 `size-8` = 32 ⇒ 16+32+16 = 64 > 56，图标会被 clipped。
                    所以这里跟 `--spacing` 一起改成 `p-3`，不是「顺手调小」。
                -->
                <SidebarGroup class="group-data-[collapsible=icon]:p-3">
                    <SidebarGroupContent>
                        <!-- task-1400 M4：图标列纵向零间距（pitch 32 = 高 32 + gap 0）使命中区相贴。
                             task-1443：4px 仍偏挤，统一提到 gap-2（8px）；不动 SidebarGroup 的 p-3 —— 横向 56px 等式
                             `2×12 + 32` 是刻意闭合的，改左右内距会把图标裁掉。 -->
                        <SidebarMenu class="gap-2">
                            <GlobalRailModule
                                v-for="module in contentModules"
                                :key="module.id"
                                :module="module"
                                :active="isModuleActive(module.id)"
                                @navigate="navigate"
                            />
                        </SidebarMenu>
                    </SidebarGroupContent>
                </SidebarGroup>
            </SidebarContent>
            <!-- task-50 B2：footer 与顶部组同一内距，折起态两个图标各自居中。 -->
            <!--
                task-214（用户 2026-11-13 裁定）：footer 里**两类东西不许混排** ——
                动作项（设置 / 退出登录，是「对应用做的事」）与框架控件（收起/展开，是
                「对这根栏做的事」）。收起属于**栏的边界**，贴最底；两者之间用 vendored
                `SidebarSeparator` 分隔（既有 token `bg-sidebar-border`，不新增色阶）。
                这里只移动、不改任何 class/tooltip/aria。
            -->
            <SidebarFooter class="group-data-[collapsible=icon]:p-3">
                <SidebarMenu class="gap-2">
                    <GlobalRailModule
                        v-for="module in footerModules"
                        :key="module.id"
                        :module="module"
                        :active="isModuleActive(module.id)"
                        @navigate="navigate"
                    />
                    <SidebarMenuItem>
                        <!--
                            task-30：折叠态下标签 span 是 `display:none` ⇒ 退出登录也是 icon-only，
                            而 `:tooltip` **不构成可访问名**（实测 `ariaSnapshot` 仍是 `- button`）；
                            名字只能由 `aria-label` 给，与可见文本同值（不新增 i18n 键）。
                        -->
                        <SidebarMenuButton
                            data-testid="global-rail-logout"
                            :aria-label="t('sidebar.logout')"
                            :tooltip="t('sidebar.logout')"
                            class="focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-sidebar-ring"
                            @click="requestLogout"
                        >
                            <LogOut class="size-4 shrink-0" aria-hidden="true" />
                            <span class="truncate group-data-[collapsible=icon]:hidden">{{
                                t("sidebar.logout")
                            }}</span>
                        </SidebarMenuButton>
                    </SidebarMenuItem>
                </SidebarMenu>
                <SidebarSeparator />
                <SidebarMenu class="gap-2">
                    <!--
                        task-189 双态切换控件（D-896 的「必须有可见切换控件」）：
                        `aria-expanded` 反映真实状态、`aria-label` 随态变化、原生 button ⇒
                        Enter/Space 可切；折叠态它自己也有 tooltip（rail 里没有文字时靠它认路）。

                        task-214：位置移到动作组之后（footer 最底）—— 控件本身一字未改。
                    -->
                    <!--
                        task-2165 / WUI-008：同一动作在同一视口只留一个可见入口。

                        <p>工作台模块（`/workbench/**`）内，工作台导航面板底栏的
                        `sidebar-collapse` 是**两级同时收起**的入口（`toggleSidebar`
                        只写 `navOpen`，`AppLayout` 把它翻成 `navPanelCollapsed`，否定
                        写法经 `useRailAwareNavOpen` 的 setter 写回存储态；展开侧栏的
                        `expandSidebar` 会先打开全局 rail）。所以工作台里本控件是第二个
                        指向同一结果的按钮，必须隐藏，而不是只改文案。</p>

                        <p>其余模块（设置 / 资源 / 日历 / 消息 …）没有工作台侧栏，
                        本控件是它们唯一的全局导航收起入口；保留并明确写「全局导航」，
                        避免和侧栏的「收起导航面板 · 会话面板」同词。</p>
                    -->
                    <SidebarMenuItem v-if="!workbenchModule">
                        <SidebarMenuButton
                            data-testid="global-rail-toggle"
                            :aria-expanded="railOpen"
                            :aria-label="
                                railOpen ? t('sidebar.globalCollapse') : t('sidebar.globalExpand')
                            "
                            :tooltip="railOpen ? undefined : t('sidebar.globalExpand')"
                            class="focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-sidebar-ring"
                            @click="railOpen = !railOpen"
                        >
                            <PanelLeftClose
                                v-if="railOpen"
                                class="size-4 shrink-0"
                                aria-hidden="true"
                            />
                            <PanelLeftOpen v-else class="size-4 shrink-0" aria-hidden="true" />
                            <span class="truncate group-data-[collapsible=icon]:hidden">{{
                                railOpen ? t("sidebar.globalCollapse") : t("sidebar.globalExpand")
                            }}</span>
                        </SidebarMenuButton>
                    </SidebarMenuItem>
                </SidebarMenu>
            </SidebarFooter>
            <SidebarRail />
        </Sidebar>
        <AlertDialog
            :open="logoutConfirmOpen"
            @update:open="(value: boolean) => (logoutConfirmOpen = value)"
        >
            <AlertDialogContent data-testid="global-rail-logout-confirm">
                <AlertDialogHeader>
                    <AlertDialogTitle>{{ t("sidebar.logoutConfirmTitle") }}</AlertDialogTitle>
                    <AlertDialogDescription>
                        {{ t("sidebar.logoutConfirmBody") }}
                    </AlertDialogDescription>
                </AlertDialogHeader>
                <AlertDialogFooter>
                    <AlertDialogCancel data-testid="global-rail-logout-cancel">
                        {{ t("common.cancel") }}
                    </AlertDialogCancel>
                    <AlertDialogAction
                        variant="destructive"
                        data-testid="global-rail-logout-confirm-action"
                        @click="handleLogout"
                    >
                        {{ t("sidebar.logout") }}
                    </AlertDialogAction>
                </AlertDialogFooter>
            </AlertDialogContent>
        </AlertDialog>
    </SidebarProvider>
</template>
