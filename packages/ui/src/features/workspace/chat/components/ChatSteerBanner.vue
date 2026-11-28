<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from "@/components/ui/collapsible";
import type { ErrorPresentation } from "../../../../lib/errorMessages";
import { shortId } from "../../../../lib/shortId";

/**
 * task-188 S3：steer 插话横幅 + 入口（task-1098 从 `ChatPanel.vue` 逐字外移）。
 */
defineProps<{
    mode: boolean;
    entryVisible: boolean;
    targets: ReadonlyArray<{ childSessionId: string; name?: string | null }>;
    targetId: string | null;
    error: ErrorPresentation | null;
}>();

defineEmits<{
    "update:targetId": [value: string | null];
    enter: [];
    exit: [];
}>();

const { t } = useI18n();
</script>

<template>
    <!-- task-188 S3：steer 插话 —— 复用既有 composer，模式横幅标注 submit 去向。 -->
    <div
        v-if="mode"
        class="mx-4 mb-2 flex flex-wrap items-center gap-2 rounded-lg border border-primary/40 bg-primary/5 px-3 py-2 text-xs"
        data-testid="steer-mode-banner"
    >
        <span class="font-medium">{{ t("steer.modeTitle") }}</span>
        <label class="inline-flex items-center gap-1">
            <span class="text-muted-foreground">{{ t("steer.targetLabel") }}</span>
            <select
                :value="targetId ?? ''"
                class="max-w-40 truncate rounded border bg-background px-1.5 py-1"
                data-testid="steer-target-select"
                @change="
                    $emit('update:targetId', ($event.target as HTMLSelectElement).value || null)
                "
            >
                <option
                    v-for="target in targets"
                    :key="target.childSessionId"
                    :value="target.childSessionId"
                >
                    {{ target.name ?? shortId(target.childSessionId) }}
                </option>
            </select>
        </label>
        <span class="text-muted-foreground">{{ t("steer.modeHint") }}</span>
        <button
            type="button"
            class="ml-auto shrink-0 font-medium text-primary transition hover:underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            data-testid="steer-cancel"
            @click="$emit('exit')"
        >
            {{ t("steer.cancel") }}
        </button>
        <div
            v-if="error"
            role="alert"
            class="basis-full text-destructive"
            data-testid="steer-error"
        >
            <p>{{ error.copy }}</p>
            <p
                v-if="error.code"
                class="mt-0.5 text-muted-foreground"
                data-testid="steer-error-code"
            >
                {{ t("errors.errorCodeLabel") }}
                <code
                    class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px]"
                    >{{ error.code }}</code
                >
            </p>
            <!-- task-782：CP 英文 detail 只允许进折叠区；无 detail 不渲染空壳。 -->
            <Collapsible v-if="error.technicalDetail">
                <CollapsibleTrigger as-child>
                    <button
                        type="button"
                        class="mt-1 rounded text-xs text-muted-foreground underline underline-offset-2"
                        data-testid="steer-error-detail-toggle"
                    >
                        {{ t("errors.technicalDetail") }}
                    </button>
                </CollapsibleTrigger>
                <CollapsibleContent>
                    <pre
                        data-testid="steer-error-detail-body"
                        class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                        >{{ error.technicalDetail }}</pre>
                </CollapsibleContent>
            </Collapsible>
        </div>
    </div>
    <button
        v-else-if="entryVisible"
        type="button"
        class="mx-4 mb-2 self-start rounded-lg border px-3 py-1.5 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        data-testid="steer-entry"
        @click="$emit('enter')"
    >
        {{ t("steer.entry") }}
    </button>
</template>
