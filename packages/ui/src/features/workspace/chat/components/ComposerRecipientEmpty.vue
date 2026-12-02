<script setup lang="ts">
import { Info, Plus } from "@lucide/vue";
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
 * 收件人；契约是「不选即只保存为普通消息，不启动 Agent 回复」。这里把「入口还在、只是现在没有可选的人」和原因
 * 一起说出来（禁用态 + tooltip + sr-only），形态照抄既有 `cc-expand-empty`。</p>
 *
 * <p><b>task-1476</b>：原来整枚 chip 的 `title`/tooltip 就是那段「不选即只保存普通消息…」的长文，
 * hover 一下就糊一整段。现在 chip 只显示名（「发送」/「抄送」），说明收进旁边的「?」按钮（默认不展开，
 * 需要时才看），与 `RecipientField` 的「? info」同一形态。sr-only 的 `hintTestid` 保留，读屏与既有
 * 断言不受影响。</p>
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
        <button
            type="button"
            :data-testid="testid"
            aria-disabled="true"
            class="inline-flex shrink-0 cursor-not-allowed items-center gap-1 rounded-full bg-muted/40 px-2 py-0.5 text-xs text-muted-foreground opacity-100 shadow-xs"
        >
            <Plus class="size-3" aria-hidden="true" />
            {{ label }}
            <span class="sr-only" :data-testid="hintTestid">{{ hint }}</span>
        </button>
        <!-- task-1476：基础操作说明默认不展示，需要时点「?」展开（与 RecipientField 同形态）。 -->
        <TooltipProvider>
            <Tooltip>
                <TooltipTrigger as-child>
                    <button
                        type="button"
                        :data-testid="`${hintTestid}-trigger`"
                        :aria-label="hint"
                        class="shrink-0 rounded p-0.5 text-muted-foreground transition-colors hover:text-foreground"
                    >
                        <Info class="size-3" aria-hidden="true" />
                    </button>
                </TooltipTrigger>
                <TooltipContent side="top">{{ hint }}</TooltipContent>
            </Tooltip>
        </TooltipProvider>
    </div>
</template>
