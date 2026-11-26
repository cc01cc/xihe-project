<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Button } from "../../../components/ui/button";
import type { ApiOrgUnitNode } from "../../../composables/api";
import type { OrgWriteMode } from "../composables/useOrgUnitWrites";

/**
 * 组织成员页的写操作工具条（task-1133 从 `OrgUnitWritePanel.vue` 外移）。
 *
 * <p>外移的直接原因：宿主文件已 972 行（error 阈值 900），file-size ratchet **拒绝任何增长**；
 * 而 F5 要求「未选单元时常驻可见的禁用原因 + `aria-describedby`」必然要加行。
 * 把工具条整体搬出是真正的减行，不是放宽判据。</p>
 */
defineProps<{
    unit: ApiOrgUnitNode | null;
    notice: string;
    noticeOk: boolean;
}>();

const emit = defineEmits<{ open: [mode: OrgWriteMode] }>();
const { t } = useI18n();

const WRITE_ACTIONS: ReadonlyArray<{ testid: string; labelKey: string; mode: OrgWriteMode }> = [
    { testid: "org-write-new-unit", labelKey: "orgMembers.writeNewUnit", mode: "create" },
    { testid: "org-write-rename", labelKey: "orgMembers.writeRename", mode: "rename" },
    { testid: "org-write-move", labelKey: "orgMembers.writeMove", mode: "move" },
    { testid: "org-write-add-member", labelKey: "orgMembers.writeAddMember", mode: "add-member" },
    {
        testid: "org-write-remove-member",
        labelKey: "orgMembers.writeRemoveMember",
        mode: "remove-member",
    },
    { testid: "org-write-change-role", labelKey: "orgMembers.writeChangeRole", mode: "roles" },
];
</script>

<template>
    <div class="flex flex-wrap items-center gap-2" data-testid="org-write-actions">
        <span
            v-for="action in WRITE_ACTIONS"
            :key="action.testid"
            :title="unit ? undefined : t('orgMembers.writeNeedsSelection')"
        >
            <Button
                type="button"
                variant="outline"
                size="sm"
                :data-testid="action.testid"
                :disabled="!unit"
                :aria-describedby="unit ? undefined : 'org-write-needs-selection'"
                @click="emit('open', action.mode)"
            >
                {{ t(action.labelKey) }}
            </Button>
        </span>
        <!-- task-1133 要求 4（F5）：禁用原因常驻可读，不能只靠 `title`（940 B 段 persistentHint=false）。 -->
        <p
            v-if="!unit"
            id="org-write-needs-selection"
            data-testid="org-write-needs-selection"
            class="w-full text-xs text-amber-600"
        >
            {{ t("orgMembers.writeNeedsSelectionHint") }}
        </p>
        <p class="w-full text-xs text-muted-foreground">{{ t("orgMembers.writeHint") }}</p>
        <p
            v-if="notice"
            class="w-full text-xs"
            :class="noticeOk ? 'text-muted-foreground' : 'text-destructive'"
            data-testid="org-write-notice"
        >
            {{ notice }}
        </p>
    </div>
</template>
