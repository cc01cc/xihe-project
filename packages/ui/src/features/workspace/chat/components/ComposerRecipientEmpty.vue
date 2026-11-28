<script setup lang="ts">
import { Plus } from "@lucide/vue";
import {
    Tooltip,
    TooltipContent,
    TooltipProvider,
    TooltipTrigger,
} from "../../../../components/ui/tooltip";

/**
 * task-1410 N5：composer 收件人栏的**空候选禁用态**（TO 与 CC 同形）。
 *
 * <p>为什么不隐藏在上一版里：TO 空候选时整条消失，用户只看到「抄送」，会以为发消息必须先选
 * 收件人；契约是「不选即由默认 TO 作答」。这里把「入口还在、只是现在没有可选的人」和原因
 * 一起说出来（禁用态 + tooltip + sr-only），形态照抄既有 `cc-expand-empty`。</p>
 */
defineProps<{
    testid: string;
    label: string;
    hint: string;
    hintTestid: string;
}>();
</script>

<template>
    <div class="flex shrink-0 items-center gap-1">
        <TooltipProvider>
            <Tooltip>
                <TooltipTrigger as-child>
                    <button
                        type="button"
                        :data-testid="testid"
                        :title="hint"
                        aria-disabled="true"
                        class="inline-flex shrink-0 cursor-not-allowed items-center gap-1 rounded-full bg-muted/40 px-2 py-0.5 text-xs text-muted-foreground opacity-100 shadow-xs"
                    >
                        <Plus class="size-3" aria-hidden="true" />
                        {{ label }}
                        <span class="sr-only" :data-testid="hintTestid">{{ hint }}</span>
                    </button>
                </TooltipTrigger>
                <TooltipContent side="top">{{ hint }}</TooltipContent>
            </Tooltip>
        </TooltipProvider>
    </div>
</template>
