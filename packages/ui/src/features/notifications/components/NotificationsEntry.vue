<script setup lang="ts">
/**
 * task-1579 / D-1964（A1）：全局「消息」页的侧栏入口。
 *
 * <p>独立成组件而不是内联进 `Sidebar.vue`：入口要读 `userQuestions` 的徽标值，
 * 而 `Sidebar.vue` 本身已贴着 file-size 基线（守卫⑱ 只许变小）—— 内联会让那一个文件的
 * 红条数上涨，把「本卡新增功能」变成「别人的基线债再涨一格」。抽出来后 `Sidebar` 只多一行引用。</p>
 *
 * <p>与 `UserQuestionsEntry` 的分工：后者是「有欠答才出现的侧栏内联答案」；
 * 本项是**恒在的页面入口**（页面里也含待审批），所以不设 `v-if`。徽标只显示**待答数**
 * （与验收口径「= `/user-questions` 条数」一致），为 0 时不渲染数字。</p>
 */
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { Inbox } from "@lucide/vue";
import { storeToRefs } from "pinia";
import { useUserQuestionsStore } from "../../workspace/stores/userQuestions";

const { t } = useI18n();
const router = useRouter();
const userQuestions = useUserQuestionsStore();
const { pendingCount } = storeToRefs(userQuestions);

function navigateNotifications(): void {
    void router.push("/notifications");
}
</script>

<template>
    <button
        type="button"
        data-testid="sidebar-notifications"
        :aria-label="t('userQuestions.pageTitle')"
        :title="t('userQuestions.pageTitle')"
        class="flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-sm text-sidebar-foreground transition-colors hover:bg-sidebar-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        @click="navigateNotifications"
    >
        <Inbox class="size-4 shrink-0" aria-hidden="true" />
        <span class="min-w-0 flex-1 truncate">{{ t("userQuestions.pageTitle") }}</span>
        <span
            v-if="pendingCount > 0"
            class="shrink-0 rounded-full bg-muted px-1.5 text-xs tabular-nums text-muted-foreground"
            data-testid="sidebar-notifications-badge"
            >{{ pendingCount }}</span
        >
    </button>
</template>
