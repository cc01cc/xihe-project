<script setup lang="ts">
/**
 * 2026-11-04 用户裁定（DSH 式过程渲染）：推理与思考/工具调用/refusal 同一渲染语言 ——
 * 单行可折叠 chip（icon + label + 首行摘要 + chevron），展开看全文。
 */
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import MarkdownRender from "markstream-vue";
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

/**
 * 推理正文与消息正文共用 Markdown 口径：标题标记后补空格，围栏代码保持原样。
 * 只处理 1–6 级标题与行首 0–3 空格；4 空格缩进按代码块处理。
 */
function normalizeMarkdownHeadings(source: string): string {
    if (!/^ {0,3}#{1,6}(?!#)\S/m.test(source)) return source;

    let fence: { marker: string; size: number } | null = null;
    return source
        .split("\n")
        .map((line) => {
            const fenceMatch = /^ {0,3}(`{3,}|~{3,})(.*)$/.exec(line);
            if (fence) {
                const marker = fenceMatch?.[1] ?? "";
                if (
                    marker &&
                    marker[0] === fence.marker &&
                    marker.length >= fence.size &&
                    !(fenceMatch?.[2] ?? "").trim()
                ) {
                    fence = null;
                }
                return line;
            }
            if (fenceMatch) {
                const marker = fenceMatch[1] ?? "";
                fence = { marker: marker[0] ?? "", size: marker.length };
                return line;
            }
            return line.replace(/^( {0,3})(#{1,6})(?!#)(?=\S)/, "$1$2 ");
        })
        .join("\n");
}

const normalizedContent = computed(() => normalizeMarkdownHeadings(props.content));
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
        <div v-if="expandable" class="leading-relaxed text-muted-foreground">
            <MarkdownRender
                class="xihe-chat-markdown"
                mode="chat"
                :content="normalizedContent"
                :final="true"
                custom-id="xihe-reasoning"
            />
        </div>
    </ProcessRow>
</template>
