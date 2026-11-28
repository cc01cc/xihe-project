<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { useEnvironmentLabels } from "../../composables/useEnvironmentLabels";
import ShortIdText from "../../../../components/ShortIdText.vue";
import type { WorkspaceJob } from "../../../../types";

/**
 * EnvironmentJobsPanel — Job 列表（可用性提示 + 计数 + 逐行读面）。
 *
 * <p>task-1069 从 `pages/WorkspaceEnvironmentView.vue` 的 1201–1280 行逐字搬移。</p>
 *
 * <p>可用性判定（`jobStartAvailable` / `jobStartReason`）**仍由父视图算好传入**：它读的是
 * `environment.jobCapability` 并且要把后端名再过一次 `executionModeLabel`（PLAN-0396 /
 * task-59）—— 那是数据层的派生，不是列表的排版。本组件里的枚举一律经
 * `useEnvironmentLabels` 映射成人话，原值只进 `title`/`data-value`（task-59 / D-1442
 * supersede 口径），未回退成 wire 直出。</p>
 */
defineProps<{
    jobs: WorkspaceJob[];
    jobStartAvailable: boolean;
    jobStartReason: string;
}>();

const { t } = useI18n();
const {
    jobSourceLabel,
    jobScopeLabel,
    executionModeLabel,
    jobDetailText,
    jobErrorText,
    jobStatusLabel,
} = useEnvironmentLabels();
</script>

<template>
    <article class="rounded-lg border p-5 md:col-span-2" data-testid="workspace-jobs-panel">
        <div class="flex flex-wrap items-center justify-between gap-3">
            <h2 class="font-medium">{{ t("workspace.environmentJobsTitle") }}</h2>
            <div class="flex items-center gap-3">
                <span
                    class="rounded border px-2 py-1 text-xs text-muted-foreground"
                    :class="jobStartAvailable ? '' : 'opacity-60 cursor-not-allowed'"
                    :aria-disabled="!jobStartAvailable"
                    :title="jobStartReason"
                    data-testid="workspace-job-start-hint"
                >
                    {{ jobStartReason }}
                </span>
                <span class="text-xs text-muted-foreground">{{
                    t("workspace.environmentJobCount", { count: jobs.length })
                }}</span>
            </div>
        </div>
        <p v-if="jobs.length === 0" class="mt-3 text-sm text-muted-foreground">
            {{ t("workspace.environmentJobsEmpty") }}
        </p>
        <ul v-else class="mt-3 divide-y text-sm">
            <li
                v-for="job in jobs"
                :key="job.jobId"
                class="flex flex-wrap items-center justify-between gap-3 py-3"
            >
                <div class="min-w-0 font-mono text-xs">
                    <p class="truncate">
                        <ShortIdText :uuid="job.jobId" :copyable="false" />
                    </p>
                    <p
                        class="mt-1 text-xs text-muted-foreground"
                        data-testid="workspace-job-secondary"
                    >
                        <span :title="job.source" :data-value="job.source">{{
                            jobSourceLabel(job.source)
                        }}</span>
                        ·
                        <span :title="job.scope" :data-value="job.scope">{{
                            jobScopeLabel(job.scope)
                        }}</span>
                        ·
                        <span
                            v-if="job.backendKind"
                            :title="job.backendKind"
                            :data-value="job.backendKind"
                            >{{ executionModeLabel(job.backendKind) }}</span
                        >
                        <span v-else>{{ t("workspace.environmentBackendUnknown") }}</span>
                        <template v-if="jobDetailText(job)"> · {{ jobDetailText(job) }}</template>
                    </p>
                    <p
                        v-if="job.errorCode"
                        class="mt-1 text-xs text-destructive"
                        data-testid="workspace-job-error"
                        role="alert"
                    >
                        {{ jobErrorText(job) }}
                        <code class="font-mono">({{ job.errorCode }})</code>
                    </p>
                </div>
                <span class="rounded border px-2 py-1 text-xs" data-testid="workspace-job-status">
                    {{ jobStatusLabel(job.status) }}
                </span>
            </li>
        </ul>
    </article>
</template>
