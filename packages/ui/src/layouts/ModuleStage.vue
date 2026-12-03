<script setup lang="ts">
import { computed } from "vue";
import { useRoute } from "vue-router";
import { moduleForPath, type GlobalModuleId } from "../lib/globalModules";
import MobileModuleStageHeader from "./MobileModuleStageHeader.vue";

/**
 * PLAN-0762 T2.2 —— 模块舞台（ModuleStage，DEV-010 §10.1）。
 *
 * <p>全局条右侧容器，一次只装一个模块：工作台（AppLayout）或设置页（SettingsLayout）。
 * 它只负责让模块拿到剩余高度；模块内部布局（导航面板 / 设置侧栏 / 内容列）仍由各模块
 * 自己的 layout 拥有。</p>
 */
const route = useRoute();
/** task-1451：设置模块改整页滚动 ⇒ 舞台不得再裁切或锁高，否则 sticky 左栏失效。 */
const documentScroll = computed(() => moduleForPath(route.path ?? "")?.id === "settings");

/**
 * task-1817 / task-1823：实例级全局模块在 390px 下没有工作区侧栏可承接导航。
 * 出口统一由舞台提供，页面本身不各造一条返回按钮。
 *
 * settings 不在这里：它已有自己的移动头（含 BackToChatButton 与设置导航抽屉），
 * 再叠一层会造成两个返回出口。其余模块由舞台统一给“返回工作台 + 全局菜单”。
 */
const MOBILE_GLOBAL_EXIT_MODULE_IDS = new Set<GlobalModuleId>([
    "calendar",
    "notifications",
    "org-members",
    "resources",
    "scheduled-tasks",
]);
const mobileGlobalModule = computed(() => {
    const module = moduleForPath(route.path ?? "");
    return module && MOBILE_GLOBAL_EXIT_MODULE_IDS.has(module.id) ? module : null;
});
</script>

<template>
    <div
        data-testid="module-stage"
        :class="[
            'relative flex min-w-0 flex-1 flex-col',
            documentScroll ? '' : 'min-h-0 overflow-hidden',
        ]"
    >
        <MobileModuleStageHeader v-if="mobileGlobalModule" :module-id="mobileGlobalModule.id" />
        <div
            :class="mobileGlobalModule ? 'flex min-h-0 flex-1 flex-col lg:contents' : 'contents'"
            data-testid="module-stage-content"
        >
            <slot />
        </div>
    </div>
</template>
