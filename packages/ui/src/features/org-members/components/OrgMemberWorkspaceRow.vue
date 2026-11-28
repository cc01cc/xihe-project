<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import OrgMemberAtomsSection from "./OrgMemberAtomsSection.vue";

/**
 * task-1517：工作区段里的一行「已加入工作区」。
 *
 * <p>行内容固定为：工作区 / 权限包 / 三段式权限 / 打开 / 移除。跳转是这一行的按钮，
 * 不再有抽屉顶部单独的「在目标工作区打开」块。</p>
 */
type AtomRow = { actionClass: string; resource?: string; label?: string };

defineProps<{
    workspace: { id: string; name: string };
    kind: "human" | "agent_principal";
    packLabel: string;
    selfAtoms: AtomRow[] | null;
    ceilingAtoms: AtomRow[] | null;
    effectiveAtoms: AtomRow[] | null;
    confirming: boolean;
    removing: boolean;
    removeDisabled: boolean;
    removeTitle?: string;
}>();
const emit = defineEmits<{
    open: [];
    "request-remove": [];
    "confirm-remove": [];
    "cancel-remove": [];
}>();
const { t } = useI18n();
</script>

<template>
    <li class="rounded-md border p-3" :data-testid="'org-member-detail-workspace-' + workspace.id">
        <div class="flex flex-wrap items-center gap-2">
            <span class="min-w-0 flex-1 truncate text-sm font-medium">{{ workspace.name }}</span>
            <Badge variant="secondary">{{ packLabel }}</Badge>
            <Button
                type="button"
                variant="outline"
                size="sm"
                :data-testid="'org-member-detail-workspace-open-' + workspace.id"
                @click="emit('open')"
            >
                {{ t("orgMembers.detailWorkspacesOpen") }}
            </Button>
            <template v-if="confirming">
                <Button
                    type="button"
                    variant="destructive"
                    size="sm"
                    :disabled="removing"
                    :data-testid="'org-member-detail-workspace-remove-confirm-' + workspace.id"
                    @click="emit('confirm-remove')"
                >
                    {{
                        removing
                            ? t("orgMembers.writeBusy")
                            : t("orgMembers.detailWorkspacesRemoveConfirm")
                    }}
                </Button>
                <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    :data-testid="'org-member-detail-workspace-remove-cancel-' + workspace.id"
                    @click="emit('cancel-remove')"
                >
                    {{ t("orgMembers.detailWorkspacesCancel") }}
                </Button>
            </template>
            <Button
                v-else
                type="button"
                variant="outline"
                size="sm"
                :disabled="removeDisabled"
                :title="removeTitle"
                :data-testid="'org-member-detail-workspace-remove-' + workspace.id"
                @click="emit('request-remove')"
            >
                {{ t("orgMembers.detailWorkspacesRemove") }}
            </Button>
        </div>
        <OrgMemberAtomsSection
            class="mt-2"
            :kind="kind"
            :self-atoms="selfAtoms"
            :ceiling-atoms="ceilingAtoms"
            :effective-atoms="effectiveAtoms"
        />
    </li>
</template>
