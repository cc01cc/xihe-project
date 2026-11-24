<script setup lang="ts">
import { Info } from "@lucide/vue";
import { useI18n } from "vue-i18n";
import { Button } from "../../components/ui/button";

const { t } = useI18n();

/**
 * task-11（DSD-1518 B / D-1220 ③ 回退）：自动化任务的**实例级总览页**。
 *
 * <p>**这个页面此刻不渲染任何数据，也不许装成渲染了**。它存在的理由只有一个：把「自动化任务」
 * 从 rail 的**工作区面板项**（随工作区上下文出现/消失，同一功能两种可见性）改成**实例级模块入口**
 * —— 入口恒在，作用域由数据面决定。入口先立，数据面后接。</p>
 *
 * <p><b>数据面缺口的显式呈现</b>：缺数据就写缺数据。**禁止**用「加载中」「暂无数据」或一张
 * 空白列表伪装成品 —— 那会让人以为「列表本来就是空的」，属于把缺口藏起来（与 uifit-1 授权
 * 总览页同口径：缺面必须显式呈现、禁推断数据）。</p>
 *
 * <p><b>task-1090（940-F7 收口）改变了两件事</b>：① 旧版把接口路径 `GET /api/v1/scheduled-tasks`
 * 与来源卡号 `task-10` 当插值参数渲染进**用户可见文案**，理由是「下游顺着卡号找实现」——那是
 * 开发者需求，对用户只是噪音，且违反「用户文案不出现内部标识」的判据（`check-copy-leak.mjs`
 * 的同一条口径）。实现线索留在代码注释、卡台账与 git 历史里即可。② 旧文案以「你不需要做其他
 * 操作」结尾，属纯安抚、不可执行。现在给出**真实可点的下一步**：本页无工作区上下文，而工作区
 * 作用域的 `/workspace/:id/scheduled-tasks` 本来就是可用面，所以引导用户去工作台选工作区，
 * 在那里创建/查看任务。标签复用既有键 `resources.workspaceMissing.action`，与
 * `ResourceWorkspaceRequired.vue` 同一先例 —— 不新增 i18n 键，避免为一句标签重建键基线。</p>
 *
 * <p><b>testid 只表达一种语义</b>：`scheduled-tasks-not-wired` = 「数据面未接入」，
 * 不是「空列表」，也不是「无权限」。将来接上端点时要**换**testid，而不是在原地改语义
 * （e2e 的 `getByTestId` 会命中相反含义，见 `InstanceReadonlyNotice.vue` 同款注释）。</p>
 *
 * <p><b>为什么本页自己当滚动容器</b>：顶层路由页直挂 `ModuleStage`（`overflow-hidden` 的裁剪盒），
 * 页面根不声明滚动就永远滚不动 —— 判据与 `OrgMembersView.vue` 同源，
 * 结构门 `internal/A03-xihe/scripts/check-ui-route-scroll.mjs` 钉的就是这条。</p>
 */
</script>

<template>
    <main
        id="main-content"
        tabindex="-1"
        class="flex min-h-0 flex-1 flex-col overflow-y-auto bg-card"
        data-testid="scheduled-tasks-page"
    >
        <header class="border-b">
            <div class="mx-auto w-full max-w-6xl px-6 pt-4 pb-3">
                <h1 class="text-2xl leading-tight font-semibold tracking-tight">
                    {{ t("workspace.scheduledTasks.overviewTitle") }}
                </h1>
                <p class="mt-1 max-w-3xl text-sm text-muted-foreground">
                    {{ t("workspace.scheduledTasks.overviewSubtitle") }}
                </p>
            </div>
        </header>
        <div class="mx-auto w-full max-w-6xl px-6 py-4">
            <div
                data-testid="scheduled-tasks-not-wired"
                class="flex items-start gap-2 rounded-md border bg-muted/40 px-3 py-2 text-xs"
            >
                <Info class="mt-0.5 size-3.5 shrink-0 text-muted-foreground" />
                <div class="min-w-0 flex-1">
                    <p class="font-medium">{{ t("workspace.scheduledTasks.notWiredTitle") }}</p>
                    <p class="mt-0.5 leading-relaxed text-muted-foreground">
                        {{ t("workspace.scheduledTasks.notWiredBody") }}
                    </p>
                    <Button as-child variant="outline" size="sm" class="mt-2">
                        <router-link to="/workbench" data-testid="scheduled-tasks-not-wired-action">
                            {{ t("resources.workspaceMissing.action") }}
                        </router-link>
                    </Button>
                </div>
            </div>
        </div>
    </main>
</template>
