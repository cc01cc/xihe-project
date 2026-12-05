<script setup lang="ts">
/**
 * 2026-11-04 用户裁定（DSH 式过程渲染）：推理与思考/工具调用/refusal 同一渲染语言 ——
 * 单行可折叠 chip（icon + label + 首行摘要 + chevron），展开看全文。
 */
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import ProcessRow, { type ProcessRowActor } from "../ProcessRow.vue";
import type { MotionState } from "../../../../../components/MotionStateIcon.vue";

const props = defineProps<{
    content: string;
    /**
     * PLAN-0659 T1.2 / BL-286: the actor that produced this reasoning block. The reasoning row
     * must carry the same actor badge as thinking/tool rows — it used to be the only process row
     * without one because this component dropped the prop.
     */
    actor?: ProcessRowActor;
    motionState?: MotionState;
    runStatus?: string | null;
    terminalOutcome?: string | null;
}>();

const { t } = useI18n();

const cancelled = computed(
    () =>
        props.runStatus === "cancelled" ||
        props.runStatus === "interrupted" ||
        props.terminalOutcome === "cancelled",
);

/**
 * 折叠行摘要 = 第一段非空文本（再截断，交给 ProcessRow 的 truncate）。
 * 取消/中断时内容是不完整的 token 流：既不做摘要，也不提供可展开的残缺正文。
 */
const summary = computed(() => {
    if (cancelled.value) return t("chat.followUpStatusCancelled");
    const line = props.content.split("\n").find((item) => item.trim());
    return line ? line.trim().slice(0, 80) : "";
});

const motionState = computed<MotionState>(() =>
    cancelled.value ? "cancelled" : (props.motionState ?? "thinking"),
);

const expandable = computed(() => !cancelled.value);
</script>

<template>
    <ProcessRow
        kind="reasoning"
        :motion-state="motionState"
        :label="t('chat.reasoning')"
        :summary="summary"
        :expandable="expandable"
        testid="process-reasoning"
        :actor="actor"
    >
        <div v-if="expandable" class="whitespace-pre-wrap leading-relaxed text-muted-foreground">
            {{ content }}
        </div>
    </ProcessRow>
</template>
