<script setup lang="ts">
import { computed, provide, onMounted, onUnmounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { useMediaQuery } from "@vueuse/core";
import { useTheme } from "./composables/useTheme";
import { useMobileSafeArea } from "./composables/useMobileSafeArea";
import { ThemeInjectionKey } from "./types";
import { useConfigStore } from "./stores/config";
import { useAuthStore } from "./stores/auth";
import { useSessionStore } from "./stores/session";
import { useCpConnectionStore } from "./stores/cpConnection";
import { Toaster } from "./components/ui/sonner";
import GlobalRail from "./components/sidebar/GlobalRail.vue";
import LoadingSurface from "./components/LoadingSurface.vue";
import ModuleStage from "./layouts/ModuleStage.vue";
import router from "./router";
import { moduleForPath } from "./lib/globalModules";

const theme = useTheme();
provide(ThemeInjectionKey, theme);
useMobileSafeArea();
const { t } = useI18n();

const authStore = useAuthStore(),
    configStore = useConfigStore(),
    sessionStore = useSessionStore(),
    cpConnection = useCpConnectionStore();

/**
 * PLAN-0762 T2.1/T2.2 —— 全局层（GlobalRail + ModuleStage）在根组件常驻一次：
 * 模块切换（工作台 / 设置）由全局条完成，模块舞台一次只装一个路由模块。
 * 全局条只在桌面（lg 及以上）渲染 —— 与既有 NavRail / 设置页 rail 的断点口径一致；
 * 移动端沿用各自的抽屉入口，不新增移动面（本卡非目标）。
 */
const isMobile = useMediaQuery("(max-width: 1023px)");
const currentRoute = computed(() => router.currentRoute.value);
/**
 * task-1451：设置模块的滚动归文档，其余模块仍锁在 100vh 应用壳内。
 * 判据与 GlobalRail 的激活态同源（`moduleForPath`），不另比路径前缀。
 */
const isSettingsModule = computed(
    () => moduleForPath(currentRoute.value.path ?? "")?.id === "settings",
);
const railVisible = computed(
    () =>
        authStore.isAuthenticated &&
        currentRoute.value.meta.requiresAuth === true &&
        !isMobile.value,
);

/**
 * WUI-009：首次导航（直达 `/settings/...`）在路由解析完懒加载块前，
 * `<router-view>` 本身是空的；`Suspense` 只能接住组件级异步 setup，接不住
 * `router.isReady()` 之前的组件解析窗口。若直接挂载 App 而不给占位，
 * `index.html` 的静态 boot 壳会在 `app.mount()` 时被清掉，随后出现一段白屏。
 *
 * 因此首帧由 App 自持一个与 boot 壳同形的 `LoadingSurface`，直到首次导航完成。
 */
const routeReady = ref(false);
router.isReady().then(
    () => {
        routeReady.value = true;
    },
    () => {
        // 初始导航失败时 CP/路由层仍会给出自己的错误面；这里只负责不再挂在 boot 态。
        routeReady.value = true;
    },
);

onMounted(async () => {
    // PLAN-0611: the initial navigation may still be resolving here. Reading `isAuthenticated`
    // before it settles sees the store's pre-navigation state and skips every post-login load
    // (config domains, sessions).
    await router.isReady();
    // task-1516：CP 可达性探针不得早于初次导航。否则深链切到另一工作区时，
    // health 会从 sessionStorage 带上旧工作区的 X-Workspace-Id。
    cpConnection.start();
    if (!authStore.isAuthenticated) return;
    // PLAN-0610 W5a: the cached user may predate the capability projection (no `capabilities`
    // field) or its capabilities may have been changed by another administrator. Refresh once
    // before the first permission-sensitive load so instance settings entries and instance config
    // layers neither flash nor disappear. Failure is soft: the cached user stays.
    await authStore.refreshCapabilities();
    // task-74：判据是 CP 的 `READ_INSTANCE_CONTENT` 原子（`ConfigController.java:89-90/:207-220`），
    // 不是 `cap:instance:admin` —— 能力位与动作原子互不蕴含，混用会造出新的不同轴。
    configStore
        .loadAllDomains({ canReadInstanceContent: authStore.canReadInstanceContent })
        .catch(() => {
            // 后端不可用时使用本地持久化配置；错误已在 store 中记录
        });
    if (authStore.currentWorkspaceId) {
        try {
            await sessionStore.loadSessions();
        } catch {
            // 拉取失败不阻塞启动；错误已在 SessionStore 中记录
        }
    }
});

onUnmounted(() => {
    cpConnection.stop();
});
</script>

<template>
    <div
        :class="[
            'flex bg-background text-foreground',
            isSettingsModule ? 'min-h-screen' : 'h-screen overflow-hidden',
        ]"
    >
        <!-- 唯一 router-view：全局层不得为鉴权页另开第二个 outlet（BL-344 的实例重挂教训）。 -->
        <GlobalRail v-if="railVisible" />
        <!--
            WUI-009：路由页是懒加载块。块解码前的首帧不能是空白内容区 —— 视图区先给
            可见的加载文案与骨架，模块解析完成后才交给路由页。
        -->
        <ModuleStage>
            <LoadingSurface
                v-if="!routeReady"
                testid="app-route-boot-loading"
                aria-busy="true"
                :rows="3"
                :label="t('common.loading')"
            />
            <Suspense v-else>
                <router-view />
                <template #fallback>
                    <LoadingSurface
                        testid="route-chunk-loading"
                        aria-busy="true"
                        :rows="2"
                        :label="t('settings.ia.domainLoading')"
                    />
                </template>
            </Suspense>
        </ModuleStage>
    </div>
    <Toaster />
</template>
