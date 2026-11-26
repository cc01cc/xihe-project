<script setup lang="ts">
import { Info, Pencil, Sparkles, Trash2 } from "@lucide/vue";
import { useI18n } from "vue-i18n";

import type { InstanceAgent } from "../../../services/instanceResources";
import { Badge } from "../../ui/badge";
import { Button } from "../../ui/button";
import { Card, CardContent } from "../../ui/card";

/**
 * 实例层「平台智能体」列表（task-1123：从 `InstanceAgentsPanel.vue` 按职责切出）。
 *
 * <p>纯展示：列表、写门三态与时间格式化全由父视图传入；行内四个动作只 emit 语义事件，
 * 所以拆分前后 DOM 结构、`instance-agent-*` testid 与 aria 名逐字不变。</p>
 */
defineProps<{
    agents: InstanceAgent[];
    canWrite: boolean;
    writeGateTitle: string | undefined;
    formatTime: (iso: string | null) => string;
}>();

defineEmits<{
    details: [agent: InstanceAgent];
    edit: [agent: InstanceAgent];
    skills: [agent: InstanceAgent];
    remove: [agent: InstanceAgent];
}>();

const { t } = useI18n();
</script>

<template>
    <Card>
        <CardContent class="pt-4">
            <div class="overflow-x-auto">
                <table class="w-full text-left text-sm" data-testid="instance-agents-table">
                    <thead class="text-xs text-muted-foreground">
                        <tr>
                            <th class="py-1.5">
                                {{ t("settings.instanceResources.columnName") }}
                            </th>
                            <th class="py-1.5">
                                {{ t("settings.instanceResources.agents.columnModel") }}
                            </th>
                            <th class="py-1.5">
                                {{ t("settings.instanceResources.columnCreated") }}
                            </th>
                            <th class="py-1.5 text-right">
                                {{ t("settings.instanceResources.columnActions") }}
                            </th>
                        </tr>
                    </thead>
                    <tbody>
                        <tr
                            v-for="agent in agents"
                            :key="agent.id"
                            :data-testid="`instance-agent-row-${agent.id}`"
                            class="border-t border-border"
                        >
                            <td class="py-2">
                                <span class="font-medium">{{ agent.name }}</span>
                                <Badge
                                    v-if="agent.disabled"
                                    variant="outline"
                                    class="ml-2 font-normal"
                                >
                                    {{ t("settings.instanceResources.agents.disabled") }}
                                </Badge>
                                <!-- task-430 A（D-1263）：契约 AgentPrincipalView 没有 description，本块永不渲染。 -->
                            </td>
                            <td class="py-2 text-xs text-muted-foreground">
                                <template v-if="agent.modelName">
                                    {{ agent.modelProvider }} / {{ agent.modelName }}
                                </template>
                                <template v-else>—</template>
                            </td>
                            <td class="py-2 text-xs text-muted-foreground">
                                {{ formatTime(agent.createdAt) }}
                            </td>
                            <td class="space-x-1 py-2 text-right">
                                <Button
                                    variant="ghost"
                                    size="icon-sm"
                                    :data-testid="`instance-agent-details-${agent.id}`"
                                    :title="t('agentPrincipalDetail.details')"
                                    @click="$emit('details', agent)"
                                >
                                    <Info class="size-3.5" aria-hidden="true" />
                                </Button>
                                <Button
                                    variant="ghost"
                                    size="icon-sm"
                                    :data-testid="`instance-agent-edit-${agent.id}`"
                                    :disabled="!canWrite"
                                    :title="
                                        canWrite
                                            ? t('settings.instanceResources.agents.editCta')
                                            : writeGateTitle
                                    "
                                    @click="$emit('edit', agent)"
                                >
                                    <Pencil class="size-3.5" aria-hidden="true" />
                                </Button>
                                <!-- task-402：技能面入口，写门文案用 420 的 writeGateTitle（不另写二态）。 -->
                                <Button
                                    variant="ghost"
                                    size="icon-sm"
                                    :data-testid="`instance-agent-skills-${agent.id}`"
                                    :disabled="!canWrite"
                                    :title="
                                        canWrite
                                            ? t('settings.instanceResources.agents.skillsCta')
                                            : writeGateTitle
                                    "
                                    @click="$emit('skills', agent)"
                                >
                                    <Sparkles class="size-3.5" aria-hidden="true" />
                                </Button>
                                <Button
                                    variant="ghost"
                                    size="icon-sm"
                                    :data-testid="`instance-agent-delete-${agent.id}`"
                                    :disabled="!canWrite"
                                    :title="
                                        canWrite
                                            ? t('settings.instanceResources.delete')
                                            : writeGateTitle
                                    "
                                    @click="$emit('remove', agent)"
                                >
                                    <Trash2 class="size-3.5" aria-hidden="true" />
                                </Button>
                            </td>
                        </tr>
                    </tbody>
                </table>
            </div>
        </CardContent>
    </Card>
</template>
