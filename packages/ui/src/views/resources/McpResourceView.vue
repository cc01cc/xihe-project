<script setup lang="ts">
import { computed } from "vue";
import { useRoute, useRouter } from "vue-router";
import { Gauge } from "@lucide/vue";
import { useI18n } from "vue-i18n";
import InstanceMcpPanel from "../../components/settings/InstanceMcpPanel.vue";
import { resolveResourceLayer, type ResourceLayer } from "../../lib/settingsIa";
import { Button } from "../../components/ui/button";
import McpBudgetPanel from "../../features/resources/mcp/McpBudgetPanel.vue";
import { useAuthStore } from "../../stores/auth";

/**
 * PLAN-0772 M2：MCP 资源页（`/resources/mcp?layer=WORKSPACE|INSTANCE`）。
 *
 * <p>只有两层：`mcp_remote_servers.workspace_id NOT NULL`（audit §F G1）⇒ 没有个人层，
 * 所以 `?layer=USER` 会被 `resolveResourceLayer` 落回默认层，而不是渲染一张空页。</p>
 *
 * <p><b>D-1432 / task-41 + task-145 / DSD-1511</b>：MCP 的「本工作区」层**搬回工作区设置**
 * （`/workspace/:id/settings?tab=mcp`）⇒ 本页只剩实例层：页签集合由
 * `visibleLayersForResource` 派生（已迁层不再出现），`?layer=WORKSPACE` 深链**静默回落**到
 * 默认层（INSTANCE）。原来的 WORKSPACE 指路卡（`WorkspaceLayerMovedNotice`）已按
 * 「MVP 前不留请到别处的空壳」整件删除。</p>
 *
 * <p><b>搬家必核权限门</b>（task-209 记过一次真事故：`McpResourceView` 搬出 `/settings` 后漏了
 * `:readonly="!auth.canWriteWorkspace"`，VIEWER 看到可编辑的 JSON 框）：那一面现在由
 * 工作区设置页的 `mcp` 页签承接，门跟着搬过去（`WorkspaceSettingsView.vue`）——
 * 本页已无编辑面，task-145 起连只读指路面也没有了。</p>
 */
/**
 * task-210（PLAN-0773 M4-2）/ task-145：`layer` prop 仍是「层不由 `?layer=` 决定」的表达方式
 * （工作区页需要钉死本工作区层时用它），删掉会让深链解析重新变成隐式顺序问题。
 * `workspaceId` prop 随指路卡一起删除 —— 本页已无任何需要工作区上下文的渲染分支。
 */
const props = defineProps<{ layer?: ResourceLayer }>();

const route = useRoute();
const router = useRouter();
const { t } = useI18n();
const auth = useAuthStore();
const layer = computed(() => props.layer ?? resolveResourceLayer("mcp", route.query.layer));
const canManageInstance = computed(() => auth.hasInstanceAdminCapability);
const budgetOpen = computed(
    () => canManageInstance.value && layer.value === "INSTANCE" && route.query.tab === "budget",
);

function setBudgetOpen(open: boolean): void {
    if (!canManageInstance.value) return;
    const query = { ...route.query };
    if (open) query.tab = "budget";
    else delete query.tab;
    void router.replace({ query });
}
</script>

<template>
    <!-- task-145：只剩实例层（已迁的 WORKSPACE 层不再渲染任何东西，深链已静默回落）。 -->
    <div v-if="layer === 'INSTANCE'" class="space-y-3">
        <div
            v-if="canManageInstance"
            class="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-muted/30 px-4 py-3"
        >
            <div class="min-w-0">
                <p class="text-sm font-medium">
                    {{ t("settings.instanceResources.mcpBudget.title") }}
                </p>
                <p class="mt-0.5 text-xs text-muted-foreground">
                    {{ t("settings.instanceResources.mcpBudget.subtitle") }}
                </p>
            </div>
            <Button
                size="sm"
                variant="outline"
                data-testid="mcp-budget-resource-entry-action"
                :aria-pressed="budgetOpen"
                @click="setBudgetOpen(!budgetOpen)"
            >
                <Gauge class="mr-1 size-3.5" aria-hidden="true" />
                {{
                    budgetOpen
                        ? t("settings.instanceResources.mcpBudget.backToServers")
                        : t("settings.instanceResources.mcpBudget.open")
                }}
            </Button>
        </div>
        <div v-if="budgetOpen" data-testid="mcp-budget-resource-view">
            <McpBudgetPanel
                layer="instance"
                :workspace-id="
                    typeof route.query.workspaceId === 'string' ? route.query.workspaceId : ''
                "
                :can-manage="canManageInstance"
            />
        </div>
        <InstanceMcpPanel v-else />
    </div>
</template>
