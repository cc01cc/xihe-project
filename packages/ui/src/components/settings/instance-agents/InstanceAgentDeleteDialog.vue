<script setup lang="ts">
import { ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";

import { logger } from "../../../lib/logger";
import { deleteInstanceAgent, type InstanceAgent } from "../../../services/instanceResources";
import {
    AlertDialog,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
} from "../../ui/alert-dialog";
import { Button } from "../../ui/button";

/**
 * 停用平台智能体的确认弹窗（task-1123：从 `InstanceAgentsPanel.vue` 切出）。
 *
 * CP 不提供主体硬删除，用户侧的“删除”是幂等停用。
 */
const props = defineProps<{ target: InstanceAgent | null }>();

const emit = defineEmits<{
    "update:target": [target: InstanceAgent | null];
    deleted: [];
}>();

const { t } = useI18n();

const submitting = ref(false);
const actionError = ref<string | null>(null);

watch(
    () => props.target,
    (target) => {
        if (!target) return;
        actionError.value = null;
        submitting.value = false;
    },
);

async function confirmDelete(): Promise<void> {
    const target = props.target;
    if (!target) return;
    submitting.value = true;
    try {
        await deleteInstanceAgent(target.id);
        emit("update:target", null);
        toast.success(t("settings.instanceResources.agents.deleted"));
        emit("deleted");
    } catch (cause) {
        actionError.value = t("settings.instanceResources.actionFailed");
        logger.warn("Failed to delete instance agent", cause);
    } finally {
        submitting.value = false;
    }
}
</script>

<template>
    <AlertDialog
        :open="target !== null"
        @update:open="(open: boolean) => !open && emit('update:target', null)"
    >
        <AlertDialogContent data-testid="instance-agent-delete-dialog">
            <AlertDialogHeader>
                <AlertDialogTitle>
                    {{ t("settings.instanceResources.agents.deleteTitle") }}
                </AlertDialogTitle>
                <AlertDialogDescription>
                    {{
                        t("settings.instanceResources.agents.deleteBody", {
                            name: target?.name ?? "",
                        })
                    }}
                </AlertDialogDescription>
            </AlertDialogHeader>
            <p
                v-if="actionError"
                data-testid="instance-agents-action-error"
                class="rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
            >
                {{ actionError }}
            </p>
            <AlertDialogFooter>
                <AlertDialogCancel data-testid="instance-agent-delete-cancel">
                    {{ t("settings.instanceResources.cancel") }}
                </AlertDialogCancel>
                <!--
                    用普通 destructive `Button`，不用 `AlertDialogAction`：后者点下即无条件关闭
                    （动作对象先被清空，异步删除还没发出去），见 `packages/ui/AGENTS.md` §Reka UI 交互陷阱。
                -->
                <Button
                    variant="destructive"
                    data-testid="instance-agent-delete-confirm"
                    :disabled="submitting"
                    @click="confirmDelete"
                >
                    {{ t("settings.instanceResources.delete") }}
                </Button>
            </AlertDialogFooter>
        </AlertDialogContent>
    </AlertDialog>
</template>
