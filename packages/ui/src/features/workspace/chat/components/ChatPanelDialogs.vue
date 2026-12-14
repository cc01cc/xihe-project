<script setup lang="ts">
import ApprovalModal from "./ApprovalModal.vue";
import ProviderBindingGuideDialog from "./ProviderBindingGuideDialog.vue";
import type { ApprovalDecisionEnvelope, ApprovalRequest } from "../../../../types";

/**
 * ChatPanel 的对话框宿主：审批与供应商绑定引导。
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
    providerShow: boolean;
    providerAgentName: string | null;
    providerDetail: string | null;
    providerCanAutoBind: boolean;
}>();

defineEmits<{
    "update:draft": [value: string];
    approve: [decision: ApprovalDecisionEnvelope];
    reject: [decision: ApprovalDecisionEnvelope];
    dismiss: [];
    providerRetry: [];
    providerClose: [];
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
    <ProviderBindingGuideDialog
        :show="providerShow"
        :agent-name="providerAgentName"
        :detail="providerDetail"
        :can-auto-bind="providerCanAutoBind"
        @close="$emit('providerClose')"
        @retry="$emit('providerRetry')"
        @settings="$emit('providerSettings')"
    />
</template>
