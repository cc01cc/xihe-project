<script setup lang="ts">
import WorkspaceView from "./WorkspaceView.vue";
</script>

<template>
    <!--
        task-1890：页面根必须提供一个**有界**的 flex 列。移动端 router-view 用
        `display:contents` 直插 `main`；这里显式声明 `h-full min-h-0 flex-col`，
        让 `WorkspaceView` 的 `h-full` 始终解析到这个有界盒，而不是依赖祖先链上
        某个 `h-full` 恰好全部成立（任一环退化为 auto，composer 就会被内容顶出视口）。
    -->
    <div
        class="flex h-full min-h-0 w-full flex-1 flex-col"
        data-testid="session-workspace-page"
    >
        <WorkspaceView />
    </div>
</template>
