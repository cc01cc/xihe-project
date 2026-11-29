/**
 * composer 元信息行（轮 · 步 · tok/s ｜ token 用量 ｜ 缓存命中）的派生数据。
 * 来源：InputArea.vue（task-1584 结构拆分，口径与注释随代码原样搬迁，无行为变更）。
 */
import { computed, ref } from "vue";
import { useI18n } from "vue-i18n";
import type { useChatStore } from "../../stores/chat";

/**
 * task-154：`usage.windowTokens` 缺失时的兜底分母。
 *
 * **它不是真值**：真实窗口由 provider 决定（131072 / 200000 / 1000000 都存在），这里只是让
 * 「本轮还没有 usage」时元信息行仍有一个自洽的分母，而不是显示 "used / —"。
 * 一旦本轮 usage 带回 `windowTokens`，本常量即被取代（见 composerContextWindowLabel）。
 */
const COMPOSER_CONTEXT_WINDOW_FALLBACK_TOKENS = 200_000;
/** 标签统一按 /1000 取整（131072 → "131k"），与旧 200k 兜底同一口径；不按 1024 折算，避免混用两种基数。 */
function formatContextWindowLabel(tokens: number): string {
    return `${Math.round(tokens / 1000)}k`;
}
const COMPOSER_CONTEXT_WINDOW_FALLBACK_LABEL = formatContextWindowLabel(
    COMPOSER_CONTEXT_WINDOW_FALLBACK_TOKENS,
);

interface ComposerMetaItem {
    key: string;
    testid: string;
    text: string;
}

export function useComposerMeta(
    chatStore: ReturnType<typeof useChatStore>,
    sessionId: () => string,
) {
    const { t } = useI18n();

    const composerRounds = ref<number | null>(null);
    const composerSteps = ref<number | null>(null);
    const composerTokensPerSecond = ref<number | null>(null);
    const composerCacheHitPercent = ref<number | null>(null);
    const composerMetaNumberFormat = new Intl.NumberFormat("en-US");

    const composerTokensUsed = computed<number | null>(() => {
        const usage = chatStore.getSessionLastUsage(sessionId());
        if (!usage) return null;
        if (typeof usage.totalTokens === "number") return usage.totalTokens;
        if (usage.inputTokens == null && usage.outputTokens == null) return null;
        return (usage.inputTokens ?? 0) + (usage.outputTokens ?? 0);
    });

    /** 当前 run 的真实上下文窗口（token）；缺失或非正数 ⇒ null，由标签回落兜底常量。 */
    const composerContextWindowTokens = computed<number | null>(() => {
        const windowTokens = chatStore.getSessionLastUsage(sessionId())?.windowTokens;
        return typeof windowTokens === "number" && windowTokens > 0 ? windowTokens : null;
    });

    const composerContextWindowLabel = computed(() =>
        composerContextWindowTokens.value == null
            ? COMPOSER_CONTEXT_WINDOW_FALLBACK_LABEL
            : formatContextWindowLabel(composerContextWindowTokens.value),
    );

    /** 轮 · 步 · tok/s 合成一段；三段都无值 ⇒ null（该项不渲染）。 */
    const composerMetaRun = computed<string | null>(() => {
        const parts: string[] = [];
        if (composerRounds.value !== null) {
            parts.push(
                t("chat.composerMeta.rounds", {
                    value: composerMetaNumberFormat.format(composerRounds.value),
                }),
            );
        }
        if (composerSteps.value !== null) {
            parts.push(
                t("chat.composerMeta.steps", {
                    value: composerMetaNumberFormat.format(composerSteps.value),
                }),
            );
        }
        if (composerTokensPerSecond.value !== null) {
            parts.push(
                t("chat.composerMeta.speed", {
                    value: composerMetaNumberFormat.format(composerTokensPerSecond.value),
                }),
            );
        }
        return parts.length ? parts.join(" · ") : null;
    });

    /** token 用量：没有 usage 就整项不渲染（不再凑 "— / 200k" 这种半真半假的组合）。 */
    const composerMetaTokens = computed<string | null>(() => {
        const used = composerTokensUsed.value;
        if (used === null) return null;
        return t("chat.composerMeta.tokens", {
            used: composerMetaNumberFormat.format(used),
            limit: composerContextWindowLabel.value,
        });
    });

    const composerMetaCache = computed<string | null>(() =>
        composerCacheHitPercent.value === null
            ? null
            : t("chat.composerMeta.cacheHit", {
                  percent: composerMetaNumberFormat.format(composerCacheHitPercent.value),
              }),
    );

    /** 有值的槽位（顺序固定，全空即空数组 ⇒ 整行不渲染）。 */
    const composerMetaItems = computed<ComposerMetaItem[]>(() =>
        [
            { key: "run", testid: "composer-meta-run", text: composerMetaRun.value },
            { key: "tokens", testid: "composer-meta-tokens", text: composerMetaTokens.value },
            { key: "cache", testid: "composer-meta-cache", text: composerMetaCache.value },
        ].filter((item): item is ComposerMetaItem => item.text !== null),
    );
    const hasComposerMeta = computed(() => composerMetaItems.value.length > 0);

    return { composerMetaItems, hasComposerMeta };
}
