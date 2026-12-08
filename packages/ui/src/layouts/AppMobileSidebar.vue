<script setup lang="ts">
import Sidebar from "../components/sidebar/Sidebar.vue";

defineProps<{
    isMobile: boolean;
    navWidth: number;
    mobileWidth: number;
}>();

const open = defineModel<boolean>("open", { required: true });
const emit = defineEmits<{ expand: [] }>();
</script>

<template>
    <!--
        移动导航抽屉必须是 body 层浮层：它是 fixed 定位，留在 SplitterGroup 内时
        会被主面板的 flex 绘制层压住（实测入口可见但 click 被 workspace-recent-sessions
        拦截）。桌面仍由 AppLayout 的 SplitterPanel 承载，移动端不渲染该 panel。
    -->
    <Teleport to="body">
        <div
            v-if="isMobile"
            data-testid="mobile-sidebar-layer"
            class="fixed inset-0 z-50"
            :class="open ? '' : 'pointer-events-none'"
        >
            <div
                v-show="open"
                data-testid="mobile-sidebar-backdrop"
                class="absolute inset-0 bg-black/50"
                @click="open = false"
            />
            <Sidebar
                v-show="open"
                v-model:open="open"
                :width="navWidth"
                :mobile-width="mobileWidth"
                :is-mobile="true"
                :force-collapsed="false"
                :resizing="false"
                @expand="emit('expand')"
            />
        </div>
    </Teleport>
</template>
