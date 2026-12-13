<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { LoaderCircle, Plus } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../components/ui/collapsible";
import type { ErrorPresentation } from "../../../lib/errorMessages";

/**
 * 定时任务列表的四种占位态（加载 / 诊断错误 / 空 / 筛选后空）。
 *
 * <p>从 \ScheduledTasksView\ 抽出的纯展示段：分支顺序、testid、class 与原模板逐字一致；
 * store 状态仍由页面持有，重试与新建经事件递回。</p>
 */
defineProps<{
    loading: boolean;
    totalCount: number;
    error: ErrorPresentation | null;
    visibleCount: number;
    canWriteWorkspace: boolean;
}>();

const emit = defineEmits<{ retry: []; create: [] }>();

const { t } = useI18n();
</script>

<template>
    <div
        v-if="loading && totalCount === 0"
        class="rounded-lg border p-6 text-sm text-muted-foreground"
        data-testid="scheduled-tasks-loading"
    >
        <LoaderCircle class="mr-1 inline-block size-4" aria-hidden="true" />
        {{ t("workspace.scheduledTasks.loading") }}
    </div>

    <!--
                本页错误条是**诊断面**（持久在屏的错误条，AGENTS.md「错误面：错误码 → 文案」）。
                只渲染 `store.error`（= presentCauseError 的 copy）不够：copy 的兜底一句正是
                「…请联系管理员并提供错误码」⇒ 文案要求用户做一件界面没提供的事（实测
                `main.innerText` 里 hasCode=false）。所以 copy 照常渲染，错误码单独给出；
                码收进折叠区，折叠态不渲染该节点，展开后可复制。原始 detail 与码同在 vendor
                Collapsible 内，默认折叠、**两者都空时不渲染空壳**（`v-if="code || technicalDetail"`）。
            -->
    <div
        v-else-if="error && totalCount === 0"
        class="rounded-lg border border-destructive/40 p-6 text-sm text-destructive"
        data-testid="scheduled-tasks-error"
    >
        <p data-testid="scheduled-tasks-error-copy" role="alert">
            {{ error.copy }}
        </p>
        <Collapsible v-if="error.code || error.technicalDetail">
            <CollapsibleTrigger as-child>
                <button
                    type="button"
                    data-testid="scheduled-tasks-error-detail-toggle"
                    class="mt-2 rounded text-xs text-muted-foreground underline underline-offset-2"
                >
                    {{ t("errors.technicalDetail") }}
                </button>
            </CollapsibleTrigger>
            <CollapsibleContent>
                <p
                    v-if="error.code"
                    data-testid="scheduled-tasks-error-code"
                    class="mt-1 text-xs text-muted-foreground"
                >
                    {{ t("errors.errorCodeLabel") }}
                    <code
                        class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                        data-testid="scheduled-tasks-error-code-value"
                        >{{ error.code }}</code
                    >
                </p>
                <pre
                    v-if="error.technicalDetail"
                    data-testid="scheduled-tasks-error-detail-body"
                    class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                    >{{ error.technicalDetail }}</pre>
            </CollapsibleContent>
        </Collapsible>
        <Button
            variant="outline"
            size="sm"
            class="mt-3"
            data-testid="scheduled-tasks-retry"
            @click="emit('retry')"
        >
            {{ t("workspace.scheduledTasks.retry") }}
        </Button>
    </div>

    <div
        v-else-if="totalCount === 0"
        class="rounded-lg border p-12 text-center text-muted-foreground"
        data-testid="scheduled-tasks-empty"
    >
        <p class="text-3xl opacity-50" aria-hidden="true">◷</p>
        <h2 class="mt-2 font-medium text-foreground">
            {{ t("workspace.scheduledTasks.emptyTitle") }}
        </h2>
        <p class="mt-1 text-sm">{{ t("workspace.scheduledTasks.emptyDescription") }}</p>
        <Button
            class="mt-4"
            size="sm"
            v-if="canWriteWorkspace"
            data-testid="scheduled-tasks-empty-create"
            @click="emit('create')"
        >
            <Plus class="mr-1 size-3.5" aria-hidden="true" />
            {{ t("workspace.scheduledTasks.create") }}
        </Button>
    </div>

    <div
        v-else-if="visibleCount === 0"
        class="rounded-lg border p-8 text-center text-sm text-muted-foreground"
        data-testid="scheduled-tasks-filter-empty"
    >
        {{ t("workspace.scheduledTasks.emptyTitle") }}
    </div>
</template>
