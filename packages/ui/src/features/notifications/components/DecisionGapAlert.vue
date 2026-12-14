<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { CheckCircle2, RefreshCw, TriangleAlert } from "@lucide/vue";
import { request, workspaceHeaders } from "../../../composables/api";
import { presentCauseError } from "../../../lib/errorMessages";
import type { EntityRef } from "../../../lib/entityRoutes";
import type { EntityPeekProjection } from "../../../lib/entityPeek";
import { Alert, AlertDescription } from "../../../components/ui/alert";
import { StatusBadge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import EntityPeekTrigger from "../../../components/EntityPeekTrigger.vue";
import LoadingSurface from "../../../components/LoadingSurface.vue";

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

const t = useT();
const runtimeT = useRuntimeT();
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
        error.value = presentCauseError(
            runtimeT,
            cause,
            t("userQuestions.decisionGap.loadFailed"),
        ).copy;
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
    <Alert
        class="rounded-xl p-4"
        :class="hasRows ? '' : 'border-border/60 bg-muted/20'"
        :variant="hasRows ? 'warning' : 'default'"
        role="status"
        data-testid="decision-gap-alert"
        :data-state="hasRows ? 'warning' : 'healthy'"
        :aria-live="hasRows ? 'polite' : undefined"
    >
        <header class="flex items-start justify-between gap-3">
            <div class="flex items-start gap-2">
                <TriangleAlert v-if="hasRows" class="mt-0.5 size-4 shrink-0" aria-hidden="true" />
                <CheckCircle2 v-else class="mt-0.5 size-4 shrink-0" aria-hidden="true" />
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
            <StatusBadge v-if="hasRows" tone="warning" :label="String(rows.length)" />
        </header>

        <LoadingSurface
            v-if="loading"
            class="mt-3"
            compact
            :rows="1"
            :label="t('userQuestions.decisionGap.loading')"
        />
        <div v-else-if="error" class="mt-3 flex items-center justify-between gap-3 text-xs">
            <Alert variant="destructive" class="flex-1">
                <AlertDescription>{{ error }}</AlertDescription>
            </Alert>
            <Button variant="outline" size="sm" @click="load">
                <RefreshCw class="mr-1 size-3.5" />
                {{ t("userQuestions.decisionGap.retry") }}
            </Button>
        </div>
        <ul v-if="!loading && !error && hasRows" class="mt-3 space-y-2">
            <li
                v-for="row in rows"
                :key="row.id"
                class="rounded-lg border border-border/60 bg-background/70 px-3 py-2"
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
    </Alert>
</template>
