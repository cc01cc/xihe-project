<script setup lang="ts">
import { computed, onMounted } from "vue";
import { useRoute } from "vue-router";
import { useI18n } from "vue-i18n";
import { useAuthStore } from "../../../stores/auth";
import WorkspaceAgentsPanel from "../components/WorkspaceAgentsPanel.vue";
import WorkspaceMembersPanel from "../components/WorkspaceMembersPanel.vue";

/**
 * PLAN-0773 M4-3（task-236）：成员从设置页 tab 提升为**工作区一级页**（order 45）。
 * 能力本体是 `WorkspaceMembersPanel`（PLAN-0565：列表 / 按 username 添加 / 改角色 /
 * AlertDialog 移除 / CP 权威），本页只做壳 —— 标题 + 同一个面板，**不复制成员逻辑、
 * 不发明第二套状态**。
 *
 * <p>`canViewMembers === false`（VIEWER）时**不渲染成员列表**，也**不发明 403 页** ——
 * 沿用设置页 tab 时代的既有语义（tab 隐藏 = 面板不渲染；PLAN-0565 裁定 #2）。三态语义
 * 与 BL-344 同口径：`undefined`（未解析）照常挂载面板（表单禁用、节点不抖动）。</p>
 *
 * <p>旧深链 `/workspace/:id/settings?tab=members` 由设置页**重定向**到本页（单入口；
 * 内容同一组件，不回落、不 404）。移动端入口 = 二级导航项本身（`MobileMembersSheet`
 * 是**会话参与者**面板，属不同域，不给本页挂）。</p>
 */
const route = useRoute(),
    auth = useAuthStore();
const { t } = useI18n();

const workspaceId = computed(() => String(route.params.workspaceId ?? "").trim());

/**
 * task-1410 N1（用户 2026-11-28 裁 (a)）：**不再有「成员 / 智能体」两个 tab** ——
 * 契约里 human 与 agent_principal 本就是一张表（`member_kind` 区分，M3-2），
 * 把「智能体」拆成第二个 tab 等于把「智能体不是成员」写进导航。
 * 现在是一份**合并的成员列表**：人类行来自 `WorkspaceMembersPanel`，智能体行来自
 * `WorkspaceAgentsPanel`，各自带「类型」徽标（人类 / 智能体），与 `/members` 同构。
 */
const agentFromQuery = computed<string | null>(() => {
    const value = route.query.agent;
    return typeof value === "string" && value.length > 0 ? value : null;
});

// 与设置页 tab 时代完全同一份 readonly 推导：角色未解析 = undefined（面板首帧禁用表单），
// 解析后 EDITOR 只读、OWNER 可管理。
const panelReadonly = computed(() =>
    auth.workspace?.workspaceRole === undefined ? undefined : !auth.canManageWorkspace,
);

/**
 * task-470：管理面判据（task-414）读的是 `/me/permissions` **原子投影**，而启动路径只加载
 * `capabilities`（`App.vue` 的 `refreshCapabilities`）——两者不是同一个面。成员页此前不加载投影，
 * 于是**直连或刷新本页**的真实 OWNER 也拿到只读面板（先逛过设置页才正常，因为那边会加载）。
 * 这里与 `DataControlsView.vue` 同形：单飞、失败 fail-closed，不新增契约、不改判据。
 */
onMounted(() => {
    void auth.ensureSelfPermissions();
});
</script>

<template>
    <section class="min-h-full" data-testid="workspace-members-page">
        <header class="border-b">
            <div class="mx-auto w-full max-w-6xl px-6 pt-4 pb-3">
                <h1
                    data-testid="workspace-members-title"
                    class="text-2xl leading-tight font-semibold tracking-tight"
                >
                    {{ t("workspaceNav.members") }}
                </h1>
                <p class="mt-1 max-w-3xl text-sm text-muted-foreground">
                    {{ t("workspace.membersPageDesc") }}
                </p>
            </div>
        </header>
        <div class="mx-auto w-full max-w-6xl px-6 py-6">
            <!--
                task-1410 N1：一份合并的成员列表。人类与智能体是同一张表的两种 `member_kind`，
                所以这里不再有「成员 / 智能体」两个 tab —— 类型由每个分段右侧的「类型」列说明。
                `?agent=<pid>`（task-1409 深链的新落点）交给智能体章去展开该主体。
            -->
            <div
                class="mb-2 flex items-center justify-between border-b pb-2 text-xs font-medium text-muted-foreground"
                data-testid="workspace-members-list-header"
            >
                <span>{{ t("workspace.membersTitle") }}</span>
                <span>{{ t("orgMembers.colKind") }}</span>
            </div>
            <div
                v-if="auth.canViewMembers !== false"
                class="space-y-4"
                data-testid="workspace-members-list"
            >
                <div
                    class="flex items-center justify-between rounded-md bg-muted/30 px-4 py-2 text-sm"
                    data-testid="workspace-members-section-human"
                >
                    <span>{{ t("workspace.membersTitle") }}</span>
                    <span class="text-muted-foreground">{{ t("orgMembers.kindHuman") }}</span>
                </div>
                <WorkspaceMembersPanel :workspace-id="workspaceId" :readonly="panelReadonly" />
                <div
                    class="flex items-center justify-between rounded-md bg-muted/30 px-4 py-2 text-sm"
                    data-testid="workspace-members-section-agent"
                >
                    <span>{{ t("workspace.boundAgents") }}</span>
                    <span class="text-muted-foreground">{{ t("orgMembers.kindAgent") }}</span>
                </div>
                <WorkspaceAgentsPanel
                    :key="workspaceId"
                    :workspace-id="workspaceId"
                    :expand-principal-id="agentFromQuery"
                />
            </div>
        </div>
    </section>
</template>
