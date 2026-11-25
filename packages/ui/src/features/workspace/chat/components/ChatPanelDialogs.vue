<script setup lang="ts">
import ApprovalModal from "./ApprovalModal.vue";
import RevertPreviewDialog from "./RevertPreviewDialog.vue";
import RevertResultDialog from "./RevertResultDialog.vue";
import ProviderBindingGuideDialog from "./ProviderBindingGuideDialog.vue";
import type { ProviderBindingGuideReason } from "../composables/ensureProviderBinding";
import type {
    ApprovalDecisionEnvelope,
    ApprovalRequest,
    CheckpointResult,
} from "../../../../types";

/**
 * ChatPanel 的对话框宿主（task-1098）：审批 / 恢复预览 / 恢复结果 / provider 绑定引导。
 * 只承载 DOM 与事件转接，状态仍归 `useChat*` composable（spec 的 findComponent 与 testid 不变）。
 */
defineProps<{
    approval: ApprovalRequest | null;
    showApproval: boolean;
    approvalBusy: boolean;
    approvalError: string | null;
    canClassify: boolean;
    queueTotal: number;
    draft: string;
    resolvedElsewhere: boolean;
    revertShow: boolean;
    revertWorkspaceId: string;
    revertSliceRef: string;
    revertBusy: boolean;
    revertError: string | null;
    revertResult: CheckpointResult | null;
    providerShow: boolean;
    providerReason: ProviderBindingGuideReason;
    providerDetail: string | null;
}>();

defineEmits<{
    "update:draft": [value: string];
    approve: [decision: ApprovalDecisionEnvelope];
    reject: [decision: ApprovalDecisionEnvelope];
    dismiss: [];
    revertConfirm: [typeChanges: string[], nestedRepos: string[], force: boolean];
    revertClose: [];
    revertRetry: [sliceRef: string];
    revertResultClose: [];
    providerClose: [];
    providerRetry: [];
    providerSettings: [];
}>();
</script>

<template>
    <ApprovalModal
        :approval="approval"
        :show="showApproval"
        :busy="approvalBusy"
        :error="approvalError"
        :can-classify="canClassify"
        :queue-total="queueTotal"
        :draft="draft"
        :resolved-elsewhere="resolvedElsewhere"
        @update:draft="$emit('update:draft', $event)"
        @approve="$emit('approve', $event)"
        @reject="$emit('reject', $event)"
        @dismiss="$emit('dismiss')"
    />
    <RevertPreviewDialog
        :show="revertShow"
        :workspace-id="revertWorkspaceId"
        :slice-ref="revertSliceRef"
        :busy="revertBusy"
        :error="revertError"
        @confirm="
            (typeChanges, nestedRepos, force) =>
                $emit('revertConfirm', typeChanges, nestedRepos, force)
        "
        @close="$emit('revertClose')"
    />
    <RevertResultDialog
        :show="revertResult !== null"
        :workspace-id="revertWorkspaceId"
        :result="revertResult"
        @retry="$emit('revertRetry', $event)"
        @close="$emit('revertResultClose')"
    />
    <ProviderBindingGuideDialog
        :show="providerShow"
        :reason="providerReason"
        :detail="providerDetail"
        @close="$emit('providerClose')"
        @retry="$emit('providerRetry')"
        @settings="$emit('providerSettings')"
    />
</template>
