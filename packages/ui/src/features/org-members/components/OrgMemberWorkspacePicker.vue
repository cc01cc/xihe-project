<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";

/**
 * task-1517：工作区段的「添加到工作区」选择器。
 *
 * <p>滚动列表 + 搜索，已加入项置灰且不可重复选择。成员关系由父组件的服务端探测结果决定，
 * 本组件只渲染与收集选择，不发请求。</p>
 */
type WorkspaceStatus = "added" | "absent" | "unconfirmed" | "denied" | "unknown";

const props = defineProps<{
    workspaces: Array<{ id: string; name: string }>;
    statuses: Record<string, WorkspaceStatus>;
    search: string;
    selected: string[];
    busy: boolean;
    problem: string;
}>();
const emit = defineEmits<{
    "update:search": [value: string];
    "update:selected": [value: string[]];
    submit: [];
}>();
const { t } = useI18n();

const filteredWorkspaces = computed(() => {
    const query = props.search.trim().toLowerCase();
    if (!query) return props.workspaces;
    return props.workspaces.filter((workspace) => workspace.name.toLowerCase().includes(query));
});

function statusOf(workspaceId: string): WorkspaceStatus {
    return props.statuses[workspaceId] ?? "unknown";
}

function toggle(workspaceId: string): void {
    if (statusOf(workspaceId) === "added") return;
    emit(
        "update:selected",
        props.selected.includes(workspaceId)
            ? props.selected.filter((entry) => entry !== workspaceId)
            : [...props.selected, workspaceId],
    );
}
</script>

<template>
    <div class="mt-4 rounded-md border p-3" data-testid="org-member-detail-workspaces-add">
        <h4 class="text-sm font-semibold">{{ t("orgMembers.detailWorkspacesAddTitle") }}</h4>
        <p class="mt-1 text-xs text-muted-foreground">
            {{ t("orgMembers.detailWorkspacesAddHint") }}
        </p>
        <p class="mt-1 text-xs text-muted-foreground">
            {{ t("orgMembers.detailWorkspacesOwnerHint") }}
        </p>
        <Input
            :model-value="search"
            class="mt-2"
            :placeholder="t('orgMembers.detailWorkspacesSearchPlaceholder')"
            data-testid="org-member-detail-workspaces-search"
            @update:model-value="emit('update:search', $event)"
        />
        <ul
            class="mt-2 flex max-h-48 flex-col gap-1 overflow-y-auto"
            data-testid="org-member-detail-workspaces-picker"
        >
            <li
                v-for="workspace in filteredWorkspaces"
                :key="'pick-' + workspace.id"
                class="flex items-center gap-2 text-sm"
            >
                <input
                    type="checkbox"
                    :checked="selected.includes(workspace.id)"
                    :disabled="statusOf(workspace.id) === 'added'"
                    :data-testid="'org-member-detail-workspaces-pick-' + workspace.id"
                    @change="toggle(workspace.id)"
                />
                <span class="min-w-0 flex-1 truncate">{{ workspace.name }}</span>
                <Badge v-if="statusOf(workspace.id) === 'added'" variant="secondary">
                    {{ t("orgMembers.detailWorkspacesAdded") }}
                </Badge>
                <span
                    v-else-if="statusOf(workspace.id) === 'denied'"
                    class="text-[10px] text-muted-foreground"
                >
                    {{ t("orgMembers.detailWorkspacesDenied") }}
                </span>
                <span
                    v-else-if="statusOf(workspace.id) === 'absent'"
                    class="text-[10px] text-muted-foreground"
                >
                    {{ t("orgMembers.detailWorkspacesAbsent") }}
                </span>
                <span
                    v-else-if="statusOf(workspace.id) === 'unconfirmed'"
                    class="text-[10px] text-muted-foreground"
                >
                    {{ t("orgMembers.detailWorkspacesUnconfirmed") }}
                </span>
            </li>
            <li
                v-if="!filteredWorkspaces.length"
                class="text-sm text-muted-foreground"
                data-testid="org-member-detail-workspaces-picker-empty"
            >
                {{ t("orgMembers.detailWorkspacesNoMatch") }}
            </li>
        </ul>
        <p v-if="selected.length" class="mt-1 text-[10px] text-muted-foreground">
            {{ t("orgMembers.detailWorkspacesSelectedCount", { count: selected.length }) }}
        </p>
        <Button
            type="button"
            size="sm"
            class="mt-2"
            :disabled="busy || !selected.length"
            data-testid="org-member-detail-workspaces-add-submit"
            @click="emit('submit')"
        >
            {{
                busy
                    ? t("orgMembers.detailWorkspacesAdding")
                    : t("orgMembers.detailWorkspacesAddSubmit")
            }}
        </Button>
        <p
            v-if="problem"
            class="mt-2 font-mono text-xs break-words text-destructive"
            data-testid="org-member-detail-workspaces-problem"
        >
            {{ problem }}
        </p>
    </div>
</template>
