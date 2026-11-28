<script setup lang="ts">
import { computed, ref } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { Copy } from "@lucide/vue";
import { Button } from "./ui/button";
import { displayShortCode, shortId } from "../lib/shortId";
import { logger } from "../lib/logger";

/**
 * task-1533｜短标识的唯一展示 + 复制元件。
 *
 * <p><b>为什么要抽这一层</b>：卡面要求「显示短码 / 复制短码 / 次级动作复制完整 UUID」三件事
 * 在每个展示位都成立。留在调用点各写一份 ⇒ 复制语义有 20 多个维护点，迟早漂回「这里复制的是
 * UUID、那里复制的是短码」。纯文本槽位（页签标题、下拉选项这类塞不进按钮的地方）直接用
 * `shortId()`，与本元件共用同一算法。</p>
 *
 * <p><b>故意不挂 `@dblclick` 复制</b>：用户原话是「中划线对于双击选择非常不友好」—— 短标识
 * 无中划线，原生双击已经能整段选中；再绑 dblclick 反而**覆盖**这个手感，与需求相反。
 * 这里只做 `select-all`（单击即整段高亮），复制走显式按钮。</p>
 *
 * <p><b>`title` 给完整值是刻意选择</b>（卡面要求 4）：短码是前缀、不是全等身份，
 * 用户悬停要能看到自己复制的到底是什么。</p>
 */
const props = withDefaults(
    defineProps<{
        /** 权威短码（服务端 `short_code` 列下发）；缺省时由 UUID 现算。 */
        shortCode?: string | null;
        /** 完整 UUID —— 真源，也是 `title` 与「复制完整 UUID」的值。 */
        uuid?: string | null;
        /** 无值时的占位。 */
        fallback?: string;
        /** 紧凑场景（表格单元格 / 勾选列表）关掉复制按钮，只留展示。 */
        copyable?: boolean;
    }>(),
    { shortCode: null, uuid: null, fallback: "—", copyable: true },
);

const { t } = useI18n();

const fullValue = computed(() => (props.uuid ?? "").trim());
const code = computed(() => displayShortCode(props.shortCode, fullValue.value, props.fallback));
/** 非 UUID 形状（slug / 摘要）本来就等价于全量 ⇒ 不挂次级动作，也不给误导性下划线。 */
const hasSeparateFull = computed(
    () => fullValue.value.length > 0 && shortId(fullValue.value) !== fullValue.value,
);
const copied = ref(false);
let resetTimer: ReturnType<typeof globalThis.setTimeout> | null = null;

function markCopied(): void {
    copied.value = true;
    if (resetTimer !== null) globalThis.clearTimeout(resetTimer);
    resetTimer = globalThis.setTimeout(() => {
        copied.value = false;
    }, 2000);
}

async function copy(value: string, kind: "short" | "full"): Promise<void> {
    if (!value) return;
    try {
        await navigator.clipboard.writeText(value);
        markCopied();
        toast.success(t(kind === "full" ? "common.shortIdCopiedFull" : "common.shortIdCopied"));
    } catch (cause: unknown) {
        // 复制失败必须可感知：静默失败会让用户以为已经拿到值。
        logger.warn("Failed to copy an identifier", cause);
        toast.error(t("common.shortIdCopyFailed"));
    }
}
</script>

<template>
    <span class="inline-flex min-w-0 items-center gap-1">
        <code
            class="select-all truncate font-mono"
            :class="
                hasSeparateFull ? 'cursor-help underline decoration-dotted underline-offset-2' : ''
            "
            :title="hasSeparateFull ? fullValue : code"
            data-testid="short-id-value"
            >{{ code }}</code
        >
        <template v-if="copyable && code !== fallback">
            <Button
                type="button"
                variant="ghost"
                size="icon-xs"
                :aria-label="t('common.shortIdCopyAria')"
                data-testid="short-id-copy"
                @click="copy(code, 'short')"
            >
                <Copy aria-hidden="true" />
            </Button>
            <Button
                v-if="hasSeparateFull"
                type="button"
                variant="ghost"
                size="icon-xs"
                class="font-mono text-[0.6rem]"
                :aria-label="t('common.shortIdCopyFullAria')"
                :title="fullValue"
                data-testid="short-id-copy-full"
                @click="copy(fullValue, 'full')"
            >
                {{ copied ? t("common.shortIdCopiedShort") : t("common.shortIdFullBadge") }}
            </Button>
        </template>
    </span>
</template>
