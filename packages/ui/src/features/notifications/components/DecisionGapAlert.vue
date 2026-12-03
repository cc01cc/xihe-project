<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { CheckCircle2, RefreshCw, TriangleAlert } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { request, workspaceHeaders } from "../../../composables/api";
import { presentCauseError } from "../../../lib/errorMessages";
import type { EntityRef } from "../../../lib/entityRoutes";
import type { EntityPeekProjection } from "../../../lib/entityPeek";
import { Button } from "../../../components/ui/button";
import EntityPeekTrigger from "../../../components/EntityPeekTrigger.vue";

interface GapDecision {
    id: string;
    title: string;
    summary: string;
    projectKey: string | null;
    status: string;
    visibility: string;
    unfulfilled: boolean;
}

const props = defineProps<{
    workspaceId: string;
    decisions?: GapDecision[];
}>();

const { t } = useI18n();
const rows = ref<GapDecision[]>(props.decisions ?? []);
const loading = ref(false);
const error = ref("");

const hasRows = computed(() => rows.value.length > 0);

function applyRows(next: GapDecision[]): void {
    rows.value = next.filter((row) => row.status === "effective" && row.unfulfilled !== false);
}

async function load(): Promise<void> {
    const workspace = props.workspaceId.trim();
    if (!workspace) {
        rows.value = [];
        return;
    }
    loading.value = true;
    error.value = "";
    try {
        const next =
            props.decisions ??
            (await request<GapDecision[]>(
                `/workspaces/${encodeURIComponent(workspace)}/decisions?screen=unfulfilled`,
                { headers: workspaceHeaders(workspace) },
            ));
        applyRows(Array.isArray(next) ? next : []);
    } catch (cause) {
        rows.value = [];
        error.value = presentCauseError(t, cause, t("userQuestions.decisionGap.loadFailed")).copy;
    } finally {
        loading.value = false;
    }
}

function entityOf(row: GapDecision): EntityRef {
    return { kind: "decision", id: row.id, workspaceId: props.workspaceId };
}

function decisionPeek(row: GapDecision): EntityPeekProjection {
    return {
        kind: "decision",
        id: row.id,
        workspaceId: props.workspaceId,
        title: row.title,
        subtitle: row.projectKey,
        statusLabel: t("workspaceDecisions.statusEffective"),
        summary: row.summary,
    };
}

watch(
    () => props.workspaceId,
    () => void load(),
);

watch(
    () => props.decisions,
    (next) => {
        if (next) {
            applyRows(next);
        }
    },
);

onMounted(() => void load());
</script>

<template>
    <section
        class="rounded-xl border p-4"
        :class="hasRows ? 'border-amber-500/40 bg-amber-500/10' : 'border-border/60 bg-muted/20'"
        data-testid="decision-gap-alert"
        :data-state="hasRows ? 'warning' : 'healthy'"
        :aria-live="hasRows ? 'polite' : undefined"
    >
        <header class="flex items-start justify-between gap-3">
            <div class="flex items-start gap-2">
                <TriangleAlert
                    v-if="hasRows"
                    class="mt-0.5 size-4 shrink-0 text-amber-700 dark:text-amber-300"
                />
                <CheckCircle2
                    v-else
                    class="mt-0.5 size-4 shrink-0 text-emerald-700 dark:text-emerald-300"
                />
                <div>
                    <h2 class="text-sm font-semibold">
                        {{
                            hasRows
                                ? t("userQuestions.decisionGap.title")
                                : t("userQuestions.decisionGap.emptyTitle")
                        }}
                    </h2>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{
                            hasRows
                                ? t("userQuestions.decisionGap.description")
                                : t("userQuestions.decisionGap.emptyDescription")
                        }}
                    </p>
                </div>
            </div>
            <span
                v-if="hasRows"
                class="rounded-full border border-amber-500/40 px-2 py-0.5 text-xs font-medium"
            >
                {{ rows.length }}
            </span>
        </header>

        <p v-if="loading" class="mt-3 flex items-center gap-2 text-xs text-muted-foreground">
            <LoaderCircle class="size-3.5" />
            {{ t("userQuestions.decisionGap.loading") }}
        </p>
        <div v-else-if="error" class="mt-3 flex items-center justify-between gap-3 text-xs">
            <span role="alert">{{ error }}</span>
            <Button variant="outline" size="sm" @click="load">
                <RefreshCw class="mr-1 size-3.5" />
                {{ t("userQuestions.decisionGap.retry") }}
            </Button>
        </div>
        <ul v-if="!loading && !error && hasRows" class="mt-3 space-y-2">
            <li
                v-for="row in rows"
                :key="row.id"
                class="rounded-lg border border-amber-500/30 bg-background/70 px-3 py-2"
            >
                <EntityPeekTrigger
                    :refValue="entityOf(row)"
                    :projection="decisionPeek(row)"
                    class="text-sm font-medium"
                >
                    {{ row.title }}
                </EntityPeekTrigger>
                <p class="mt-1 line-clamp-2 text-xs text-muted-foreground">{{ row.summary }}</p>
                <p v-if="row.projectKey" class="mt-1 font-mono text-[10px] text-muted-foreground">
                    {{ row.projectKey }}
                </p>
            </li>
        </ul>
    </section>
</template>
