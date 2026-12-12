<script setup lang="ts">
/**
 * 过程行渲染：思考、推理、工具调用与 refusal 统一成单行可折叠 chip ——
 * `[icon] label ｜ 截断摘要 ｜ 右侧耗时徽标 + 状态文字 + chevron`。
 *
 * - 默认折叠；只有给了默认 slot（展开体）且 `expandable` 才渲染 chevron 与可点行为；
 * - 失败态（failed / refused）在折叠行上就有颜色与文字（`failed` ⇒ 红色 label + `data-failed`），
 *   不必展开才知道；
 * - 纯展示组件：不做 i18n、不碰业务状态；`expanded` 可 v-model 受控（ToolCallCard 用它保留
 *   「有 diagnostics 时自动展开」的行为）。
 *
 * `actor` = 该过程行的产出主体，由主线程按「线程是否混主体」决定传不传（单主体线程不重复刷
 * 身份）；徽标颜色中立，靠首字母与名字区分。
 */
import { computed, useSlots } from "vue";
import { ChevronDown } from "@lucide/vue";
import type { Component } from "vue";
import MotionStateIcon, { type MotionState } from "../../../../components/MotionStateIcon.vue";
import StatusTransition from "../../../../components/StatusTransition.vue";

export interface ProcessRowActor {
    name: string;
    initials: string;
    /** 主体类型：过程行只用于 DOM 断言/图标语义，不靠颜色区分（颜色中立裁定）。 */
    kind?: "HUMAN" | "AGENT";
    /** 参与者 id（仅供 `data-actor-principal-id` 断言/排障；UUID 不上屏）。 */
    principalId?: string;
}

const props = withDefaults(
    defineProps<{
        /** 过程类型：进 `data-process-kind`，供样式与矩阵断言区分。 */
        kind: "thinking" | "reasoning" | "tool" | "refusal";
        label: string;
        /** 单行截断摘要（参数首行 / 推理首行等）。 */
        summary?: string;
        /** 右侧耗时徽标（如 `0.4s`），tabular-nums。 */
        meta?: string;
        /** 右侧状态文字（如《已完成》《已拒绝》），与 `tone` 一起着色。 */
        status?: string;
        /** 状态/图标 tone（Tailwind text-* class）。 */
        tone?: string;
        icon?: Component;
        iconClass?: string;
        /** When set, the icon is rendered through the shared motion primitive. */
        motionState?: MotionState;
        /** 失败/拒绝：折叠行红色 + `data-failed`（不展开也可见）。 */
        failed?: boolean;
        /** 是否有展开体（无 slot 时也可显式关闭）。 */
        expandable?: boolean;
        /** 容器 testid（默认 `process-row`）。 */
        testid?: string;
        /** 折叠按钮 testid（默认 `process-row-toggle`；ToolCallCard 传 `tool-card-toggle`）。 */
        toggleTestid?: string;
        /** 产出主体徽标（首字母 + 名字）。缺省 = 不标注（单主体线程）。 */
        actor?: ProcessRowActor;
        /** Run-local step number. The row keeps a fixed column so #9/#10 do not shift the rest. */
        step?: number;
        /** Total steps in this run; presentation-only. */
        totalSteps?: number;
        /** True when this row belongs to an overlapping batch. */
        parallel?: boolean;
        /** Failed, pending and waiting rows are never hidden behind a chevron by default. */
        autoExpand?: boolean;
    }>(),
    {
        // Vue 会把「缺省的 Boolean prop」cast 成 false，所以这里必须显式默认 true。
        expandable: true,
        testid: "process-row",
        toggleTestid: "process-row-toggle",
    },
);

const expanded = defineModel<boolean>("expanded", { default: false });
const slots = useSlots();
if (props.autoExpand) expanded.value = true;

const canExpand = computed(() => props.expandable && Boolean(slots.default));

function toggle(): void {
    if (canExpand.value) expanded.value = !expanded.value;
}
</script>

<template>
    <div
        class="my-1 overflow-hidden rounded-md border border-border/60 bg-muted/20"
        :class="{ 'process-row-failed': failed }"
        :data-testid="testid"
        :data-process-kind="kind"
        :data-failed="failed ? 'true' : undefined"
        :data-has-actor="actor ? 'true' : undefined"
        :data-step="step"
        :data-total-steps="totalSteps"
        :data-parallel="parallel ? 'true' : undefined"
    >
        <button
            type="button"
            class="flex w-full items-center gap-1.5 px-2 py-1 text-left text-xs transition-colors"
            :class="canExpand ? 'hover:bg-accent/40' : 'cursor-default'"
            :aria-expanded="canExpand ? expanded : undefined"
            :data-testid="toggleTestid"
            @click="toggle"
        >
            <span
                v-if="step"
                class="w-7 shrink-0 text-right font-mono text-[11px] tabular-nums text-muted-foreground"
                data-testid="process-row-step"
                >#{{ step }}</span
            >
            <MotionStateIcon
                v-if="motionState"
                :state="motionState"
                class="shrink-0"
                :class="[iconClass ?? tone ?? 'text-muted-foreground']"
            />
            <component
                :is="icon"
                v-else-if="icon"
                class="size-3.5 shrink-0"
                :class="[iconClass ?? tone ?? 'text-muted-foreground']"
                aria-hidden="true"
            />
            <span
                class="shrink-0 font-medium"
                :class="failed ? 'text-destructive' : 'text-foreground'"
                >{{ label }}</span
            >
            <span
                v-if="summary"
                class="min-w-0 flex-1 truncate text-foreground/60"
                data-testid="process-row-summary"
                >{{ summary }}</span
            >
            <span v-else class="min-w-0 flex-1" />
            <!--
                产出主体徽标。颜色中立（不新增色值）：首字母圆点加名字，
                `kind`/`principalId` 只进 data-* 供断言与排障；名字用 `title` 兜住截断。
            -->
            <span
                v-if="actor"
                class="flex min-w-0 shrink items-center gap-1"
                :title="actor.name"
                data-testid="process-row-actor"
                :data-actor-principal-id="actor.principalId"
                :data-actor-kind="actor.kind"
            >
                <!--
                    首字母圆点用 `size-4`：`size-3.5` 的内容盒扣掉左右边框后不足 12px，
                    12px 的 CJK 首字会被裁掉。两个值都是 `--spacing` 的单位数而非 px，
                    改栅格时随之变化。
                -->
                <span
                    class="flex size-4 shrink-0 items-center justify-center rounded-full border bg-muted text-xs leading-none font-medium text-foreground"
                    aria-hidden="true"
                    data-testid="process-row-actor-initials"
                    >{{ actor.initials }}</span
                >
                <span class="max-w-24 truncate text-xs text-foreground/60">{{ actor.name }}</span>
            </span>
            <span
                v-if="meta"
                class="w-12 shrink-0 text-right tabular-nums text-xs text-foreground/60"
                data-testid="process-row-meta"
                >{{ meta }}</span
            >
            <span
                v-if="status"
                class="w-16 shrink-0 text-right text-xs"
                :class="tone"
                data-testid="process-row-status"
            >
                <StatusTransition :state="motionState ?? status" :label="status" :live="false" />
            </span>
            <ChevronDown
                v-if="canExpand"
                class="size-3.5 shrink-0 text-muted-foreground transition-transform"
                :class="expanded ? 'rotate-180' : ''"
                aria-hidden="true"
                data-testid="process-row-chevron"
            />
        </button>
        <!-- 常驻行（如 tool-call-waiting-on）：折叠态也可见，不参与展开体。 -->
        <slot name="extra" />
        <div v-if="canExpand && expanded" class="border-t border-border/60 px-2 py-1.5 text-xs">
            <slot />
        </div>
    </div>
</template>

<style scoped>
.process-row-failed {
    box-shadow: inset 2px 0 0 var(--destructive);
}
</style>
