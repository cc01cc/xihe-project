<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { LoaderCircle, RefreshCw, TriangleAlert } from "@lucide/vue";
import { request, workspaceHeaders } from "../../../composables/api";
import { presentCauseError } from "../../../lib/errorMessages";
import { Button } from "../../../components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../../components/ui/empty";

interface GapDecision {
    id: string;
    title: string;
    summary: string;
    projectKey: string | null;
    status: string;
    visibility: string;
    unfulfilled: boolean;
    href?: string;
}

interface ResolvedRef {
    type: string;
    id: string;
    title: string;
    href: string;
}

const props = defineProps<{
    workspaceId: string;
    decisions?: GapDecision[];
}>();

const { t } = useI18n();
const rows = ref<GapDecision[]>(props.decisions ?? []);
const hrefById = ref<Record<string, string>>({});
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
        await resolveHrefs(workspace);
    } catch (cause) {
        rows.value = [];
        hrefById.value = {};
        error.value = presentCauseError(t, cause, t("userQuestions.decisionGap.loadFailed")).copy;
    } finally {
        loading.value = false;
    }
}

async function resolveHrefs(workspace: string): Promise<void> {
    if (!hasRows.value) {
        hrefById.value = {};
        return;
    }
    const refs = rows.value.map((row) => ({ type: "decision", id: row.id }));
    const resolved = await request<ResolvedRef[]>(
        `/workspaces/${encodeURIComponent(workspace)}/refs/resolve`,
        {
            method: "POST",
            headers: workspaceHeaders(workspace),
            body: JSON.stringify({ refs, includeBacklinks: false }),
        },
    );
    const next: Record<string, string> = {};
    for (const item of resolved) {
        if (item.type === "decision" && item.href) {
            next[item.id] = item.href;
        }
    }
    hrefById.value = next;
}

function hrefOf(row: GapDecision): string {
    return row.href || hrefById.value[row.id] || "";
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
            void resolveHrefs(props.workspaceId.trim()).catch((cause) => {
                error.value = presentCauseError(
                    t,
                    cause,
                    t("userQuestions.decisionGap.resolveFailed"),
                ).copy;
            });
        }
    },
);

onMounted(() => void load());
</script>

<template>
    <section
        class="rounded-xl border border-amber-500/40 bg-amber-500/10 p-4"
        data-testid="decision-gap-alert"
        aria-live="polite"
    >
        <header class="flex items-start justify-between gap-3">
            <div class="flex items-start gap-2">
                <TriangleAlert class="mt-0.5 size-4 shrink-0 text-amber-700 dark:text-amber-300" />
                <div>
                    <h2 class="text-sm font-semibold">
                        {{ t("userQuestions.decisionGap.title") }}
                    </h2>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ t("userQuestions.decisionGap.description") }}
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
            <LoaderCircle class="size-3.5 animate-spin" />
            {{ t("userQuestions.decisionGap.loading") }}
        </p>
        <div v-else-if="error" class="mt-3 flex items-center justify-between gap-3 text-xs">
            <span role="alert">{{ error }}</span>
            <Button variant="outline" size="sm" @click="load">
                <RefreshCw class="mr-1 size-3.5" />
                {{ t("userQuestions.decisionGap.retry") }}
            </Button>
        </div>
        <Empty v-else-if="!hasRows" class="py-4">
            <EmptyHeader>
                <EmptyTitle>{{ t("userQuestions.decisionGap.emptyTitle") }}</EmptyTitle>
                <EmptyDescription>{{
                    t("userQuestions.decisionGap.emptyDescription")
                }}</EmptyDescription>
            </EmptyHeader>
        </Empty>
        <ul v-else class="mt-3 space-y-2">
            <li
                v-for="row in rows"
                :key="row.id"
                class="rounded-lg border border-amber-500/30 bg-background/70 px-3 py-2"
            >
                <a
                    v-if="hrefOf(row)"
                    :href="hrefOf(row)"
                    class="text-sm font-medium underline-offset-4 hover:underline"
                >
                    {{ row.title }}
                </a>
                <span v-else class="text-sm font-medium">{{ row.title }}</span>
                <p class="mt-1 line-clamp-2 text-xs text-muted-foreground">{{ row.summary }}</p>
                <p v-if="row.projectKey" class="mt-1 font-mono text-[10px] text-muted-foreground">
                    {{ row.projectKey }}
                </p>
            </li>
        </ul>
    </section>
</template>
