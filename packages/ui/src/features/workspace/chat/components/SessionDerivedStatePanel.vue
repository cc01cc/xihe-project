<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { formatDateTime } from "../../../../lib/dateFormat";
import type { SessionDerivedActiveChild, SessionDerivedTerminalNotice } from "../../../../types";

const props = defineProps<{
    activeChildren: SessionDerivedActiveChild[];
    terminalNotices: SessionDerivedTerminalNotice[];
    loading?: boolean;
    error?: boolean;
}>();

const emit = defineEmits<{
    retry: [];
}>();

const { t } = useI18n();
const visible = computed(
    () =>
        props.loading ||
        props.error ||
        props.activeChildren.length > 0 ||
        props.terminalNotices.length > 0,
);

/**
 * 时间读数走 `lib/dateFormat.ts`：`Intl.DateTimeFormat(undefined, …)` 用的是浏览器语言，与界面
 * 语言（`i18n.global.locale`，用户可切）是两条轴，所以必须显式按界面语言格式化。
 * 粒度 = 到分钟、不带秒 ⇒ `formatDateTime(..., { seconds: false })`；显式字段而非 `dateStyle`，
 * 因为 `dateStyle` 的两位年与非补零小时是 locale 数据里的产物，取不到「两种语言逐字符一致」的解。
 */
function formatTime(value: string): string {
    return formatDateTime(value, value, { seconds: false });
}
</script>

<template>
    <section
        v-if="visible"
        data-testid="session-derived-state"
        :aria-label="t('chat.derivedStateTitle')"
        aria-live="polite"
        class="mx-4 my-2 rounded-lg border border-border bg-muted/20 p-3"
    >
        <div class="flex items-center justify-between gap-3">
            <h2 class="text-sm font-medium text-foreground">{{ t("chat.derivedStateTitle") }}</h2>
            <span
                v-if="loading"
                class="text-xs text-muted-foreground"
                data-testid="derived-state-loading"
            >
                {{ t("chat.derivedStateLoading") }}
            </span>
        </div>

        <div
            v-if="error"
            class="mt-2 flex items-center gap-2 text-xs text-destructive"
            role="status"
            data-testid="derived-state-error"
        >
            <span class="line-clamp-2 min-w-0 flex-1">{{
                t("chat.derivedStateRefreshError")
            }}</span>
            <button
                type="button"
                data-testid="derived-state-retry"
                class="shrink-0 rounded border px-1.5 py-0.5 text-xs font-medium text-muted-foreground transition hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                @click="emit('retry')"
            >
                {{ t("common.retry") }}
            </button>
        </div>

        <section v-if="activeChildren.length" class="mt-3" aria-labelledby="derived-active-heading">
            <h3 id="derived-active-heading" class="text-xs font-medium text-muted-foreground">
                {{ t("chat.derivedStateActive") }}
            </h3>
            <ul class="mt-1 space-y-1" data-testid="derived-active-children">
                <li
                    v-for="child in activeChildren"
                    :key="child.runId"
                    class="flex min-w-0 items-center justify-between gap-3 rounded-md bg-background/60 px-2.5 py-2 text-sm"
                    data-testid="derived-active-child"
                >
                    <span class="min-w-0 truncate text-foreground">
                        {{ child.name ?? t("chat.derivedStateUnnamedChild") }}
                    </span>
                    <span
                        class="shrink-0 text-xs text-muted-foreground"
                        data-testid="derived-child-status"
                    >
                        {{ t(`chat.derivedStateStatus.${child.status}`) }}
                    </span>
                </li>
            </ul>
        </section>

        <section
            v-if="terminalNotices.length"
            class="mt-3"
            aria-labelledby="derived-terminal-heading"
        >
            <h3 id="derived-terminal-heading" class="text-xs font-medium text-muted-foreground">
                {{ t("chat.derivedStateTerminal") }}
            </h3>
            <ul class="mt-1 space-y-1" data-testid="derived-terminal-notices">
                <li
                    v-for="notice in terminalNotices"
                    :key="notice.runId"
                    class="flex min-w-0 items-center justify-between gap-3 rounded-md bg-background/60 px-2.5 py-2 text-sm"
                    data-testid="derived-terminal-notice"
                >
                    <span class="min-w-0 truncate text-foreground">
                        {{ notice.name ?? t("chat.derivedStateUnnamedChild") }}
                    </span>
                    <span class="flex shrink-0 items-center gap-2 text-xs text-muted-foreground">
                        <span data-testid="derived-terminal-state">{{
                            t(`chat.derivedStateOutcome.${notice.state}`)
                        }}</span>
                        <time :datetime="notice.terminalAt">{{
                            formatTime(notice.terminalAt)
                        }}</time>
                    </span>
                </li>
            </ul>
        </section>
    </section>
</template>
