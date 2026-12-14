<script setup lang="ts">
import { useRuntimeT, useT } from "@/i18n/useT";
import { actionClassLabel as actionLabel } from "../../lib/actionClassLabels";
import type { AuthorizationExplainView } from "../../composables/api";
import { Badge } from "../../components/ui/badge";
import { Button } from "../../components/ui/button";
import { Input } from "../../components/ui/input";
import SettingsErrorSurface from "../../components/settings/SettingsErrorSurface.vue";
import { shortId as crockfordShortId } from "../../lib/shortId";

/**
 * 「以当前身份查询」段：输入 actionClass / resource，展示 CP 的 explain 结果。
 *
 * <p>输入值用 v-model 双向绑定回页面持有的 ref（子组件不留第二份状态）；
 * 查询由页面发起，本组件只把提交与重试经事件递回。</p>
 */
const actionClass = defineModel<string>("actionClass", { required: true });
const resource = defineModel<string>("resource", { required: true });

defineProps<{
    explainLoading: boolean;
    explainInvalid: boolean;
    explainCause: unknown | null;
    explainResult: AuthorizationExplainView | null;
    explainMissing: AuthorizationExplainView["missingAtom"] | null;
    explainMatched: NonNullable<AuthorizationExplainView["matchedGrantRefs"]>;
    explainLevels: AuthorizationExplainView["evaluatedLevels"];
}>();

const emit = defineEmits<{ run: [] }>();

const t = useT();
const runtimeT = useRuntimeT();
const shortId = (value: string | null | undefined): string => crockfordShortId(value, "—");
</script>

<template>
    <section class="space-y-3" data-testid="authorization-explain-section">
        <h2 class="text-sm font-semibold text-foreground">
            {{ t("settings.authorizationOverview.explain.title") }}
        </h2>
        <p class="text-xs text-muted-foreground" data-testid="authorization-explain-note">
            {{ t("settings.authorizationOverview.explain.note") }}
        </p>

        <!--
            查询过滤表单：输入只拼 explain 查询参数（actionClassRequired / resource），没有逐字段校验
            规则，非法值由 CP 的 explain 接口报回。按 `scripts/check-form-validation.mjs:15-16` 的
            判据显式标 `data-form-kind="filter"`，门跳过其子树。
        -->
        <form
            class="flex flex-wrap items-end gap-2"
            data-form-kind="filter"
            @submit.prevent="emit('run')"
        >
            <label class="space-y-1">
                <span class="block text-xs text-muted-foreground">
                    {{ t("settings.authorizationOverview.explain.actionClass") }}
                </span>
                <Input
                    v-model="actionClass"
                    data-testid="authorization-explain-action-class"
                    class="w-56"
                    :placeholder="t('settings.authorizationOverview.explain.actionClassExample')"
                />
            </label>
            <label class="space-y-1">
                <span class="block text-xs text-muted-foreground">
                    {{ t("settings.authorizationOverview.explain.resource") }}
                </span>
                <Input
                    v-model="resource"
                    data-testid="authorization-explain-resource"
                    class="w-56"
                    placeholder="*"
                />
            </label>
            <Button
                type="submit"
                size="sm"
                :disabled="explainLoading"
                data-testid="authorization-explain-submit"
            >
                {{ t("settings.authorizationOverview.explain.submit") }}
            </Button>
        </form>

        <p
            v-if="explainInvalid"
            class="text-xs text-destructive"
            data-testid="authorization-explain-invalid"
        >
            {{ t("settings.authorizationOverview.explain.needActionClass") }}
        </p>

        <SettingsErrorSurface v-if="explainCause" :cause="explainCause" />

        <div
            v-else-if="explainResult"
            class="space-y-2 rounded-md border border-border px-3 py-2"
            data-testid="authorization-explain-result"
        >
            <div class="flex flex-wrap items-center gap-2">
                <Badge :variant="explainResult.allowed ? 'secondary' : 'destructive'">
                    {{
                        explainResult.allowed
                            ? t("settings.authorizationOverview.explain.allowed")
                            : t("settings.authorizationOverview.explain.denied")
                    }}
                </Badge>
                <span
                    v-if="!explainResult.allowed && explainResult.deepestMissingLevel"
                    class="text-xs text-muted-foreground"
                    data-testid="authorization-explain-deepest-level"
                >
                    {{ explainResult.deepestMissingLevel }}
                </span>
            </div>

            <div
                v-if="!explainResult.allowed && explainMissing"
                class="space-y-1"
                data-testid="authorization-explain-missing-atom"
            >
                <p class="text-xs text-muted-foreground">
                    {{ t("settings.authorizationOverview.explain.missingAtom") }}
                </p>
                <div class="flex flex-wrap items-center gap-2 text-xs">
                    <code
                        class="font-mono text-[11px] text-foreground"
                        :title="explainMissing.actionClass"
                        >{{ actionLabel(explainMissing.actionClass, runtimeT) }}</code
                    >
                    <code class="font-mono text-[11px] text-muted-foreground">{{
                        explainMissing.resource
                    }}</code>
                    <span v-if="explainMissing.levelLabel" class="text-muted-foreground">
                        {{ explainMissing.levelLabel }}
                    </span>
                    <span v-if="explainMissing.reason" class="text-muted-foreground">
                        {{ explainMissing.reason }}
                    </span>
                </div>
            </div>

            <div class="space-y-1" data-testid="authorization-explain-levels">
                <p class="text-xs text-muted-foreground">
                    {{ t("settings.authorizationOverview.explain.evaluated") }}
                </p>
                <ul class="space-y-0.5">
                    <li
                        v-for="level in explainLevels"
                        :key="level.level"
                        class="flex flex-wrap items-center gap-2 text-xs"
                        data-testid="authorization-explain-level-row"
                    >
                        <span class="text-foreground">{{ level.label || level.level }}</span>
                        <span class="text-muted-foreground"
                            >{{ level.matched }} / {{ level.atomCount }}</span
                        >
                    </li>
                </ul>
            </div>

            <div class="space-y-1" data-testid="authorization-explain-matched">
                <p class="text-xs text-muted-foreground">
                    {{ t("settings.authorizationOverview.explain.matched") }}
                </p>
                <p
                    v-if="explainMatched.length === 0"
                    class="text-xs text-muted-foreground"
                    data-testid="authorization-explain-matched-empty"
                >
                    {{ t("settings.authorizationOverview.explain.noMatch") }}
                </p>
                <ul v-else class="space-y-0.5">
                    <li
                        v-for="ref in explainMatched"
                        :key="`${ref.level}:${ref.grantId}:${ref.actionClass}`"
                        class="flex flex-wrap items-center gap-2 text-xs"
                        data-testid="authorization-explain-matched-row"
                    >
                        <code
                            class="font-mono text-[11px] text-foreground"
                            :title="ref.actionClass"
                            >{{ actionLabel(ref.actionClass, runtimeT) }}</code
                        >
                        <code class="font-mono text-[11px] text-muted-foreground">{{
                            ref.grantSource
                        }}</code>
                        <span class="font-mono text-[11px] text-muted-foreground/80">
                            {{ shortId(ref.grantId) }}
                        </span>
                    </li>
                </ul>
            </div>
        </div>
    </section>
</template>
