<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { RefreshCw, ShieldCheck } from "@lucide/vue";
import type { PendingApprovalSummary } from "../../../types";
import { formatDateTime } from "../../../lib/dateFormat";
import { shortId } from "../../../lib/shortId";
import { Alert, AlertDescription } from "../../../components/ui/alert";
import { Button } from "../../../components/ui/button";
import { Empty, EmptyHeader, EmptyTitle } from "../../../components/ui/empty";
import LoadingSurface from "../../../components/LoadingSurface.vue";

/**
 * 「待你审批」纯展示区。
 *
 * <p>从 `NotificationsView` 拆出以守住单文件体积门；状态仍由页面持有：
 * `available` 是 WUI-002 的工作区上下文判定，`rows/loading/error` 是 store 投影，
 * 子组件只负责呈现与转发 `retry` / `open`，不自行发请求。</p>
 */
const props = defineProps<{
    available: boolean;
    rows: readonly PendingApprovalSummary[];
    loading: boolean;
    error: string | null;
    resolvingSession: string | null;
}>();

const emit = defineEmits<{
    retry: [];
    open: [sessionId: string];
}>();

const { t } = useI18n();

const total = computed(() => props.rows.reduce((sum, row) => sum + row.count, 0));
</script>

<template>
    <div class="flex flex-col gap-3" data-testid="notifications-approvals">
        <h2 class="flex items-center gap-1.5 text-sm font-medium">
            <ShieldCheck class="size-4 text-muted-foreground" aria-hidden="true" />
            {{ t("userQuestions.sectionApprovals") }}
            <span
                v-if="available"
                class="text-xs font-normal text-muted-foreground"
                data-testid="notifications-approvals-total"
            >
                {{ t("userQuestions.approvalsCount", { count: total }) }}
            </span>
        </h2>
        <Alert
            v-if="!available"
            variant="info"
            role="status"
            class="text-xs"
            data-testid="notifications-approvals-unavailable"
        >
            <AlertDescription>{{ t("userQuestions.approvalsNoWorkspace") }}</AlertDescription>
        </Alert>
        <LoadingSurface
            v-else-if="loading && rows.length === 0"
            compact
            :rows="1"
            :label="t('userQuestions.approvalsLoading')"
            testid="notifications-approvals-loading"
        />
        <div
            v-else-if="error"
            class="flex items-center gap-2 text-xs"
            data-testid="notifications-approvals-error"
        >
            <Alert variant="destructive" class="flex-1">
                <AlertDescription>{{ t("userQuestions.approvalsFailed") }}</AlertDescription>
            </Alert>
            <Button
                variant="outline"
                size="sm"
                data-testid="notifications-approvals-retry"
                @click="emit('retry')"
            >
                <RefreshCw class="size-3.5" aria-hidden="true" />
                {{ t("userQuestions.retry") }}
            </Button>
        </div>
        <Empty
            v-else-if="rows.length === 0"
            class="border-0 p-2"
            data-testid="notifications-approvals-empty"
            role="status"
        >
            <EmptyHeader>
                <EmptyTitle class="text-xs">{{ t("userQuestions.approvalsEmpty") }}</EmptyTitle>
            </EmptyHeader>
        </Empty>
        <div v-else class="flex flex-col gap-2">
            <div
                v-for="row in rows"
                :key="row.sessionId"
                class="flex flex-wrap items-center gap-2 rounded-md border border-border/60 p-2 text-sm"
                :data-testid="`notifications-approval-row-${row.sessionId}`"
            >
                <span class="min-w-0 flex-1 truncate">{{
                    t("userQuestions.approvalsSession", { id: shortId(row.sessionId) })
                }}</span>
                <span class="text-xs tabular-nums text-muted-foreground">{{ row.count }}</span>
                <span class="text-xs text-muted-foreground">
                    {{
                        t("userQuestions.approvalsOldest", {
                            time: formatDateTime(row.oldestRequestedAt),
                        })
                    }}
                </span>
                <Button
                    variant="outline"
                    size="sm"
                    :disabled="resolvingSession === row.sessionId"
                    :data-testid="`notifications-approvals-open-${row.sessionId}`"
                    @click="emit('open', row.sessionId)"
                >
                    {{ t("userQuestions.approvalsOpen") }}
                </Button>
            </div>
        </div>
    </div>
</template>
