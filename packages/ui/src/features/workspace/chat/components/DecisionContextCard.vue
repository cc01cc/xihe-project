<script setup lang="ts">
import { onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { BookOpenCheck, LoaderCircle, RefreshCw } from "@lucide/vue";
import { request, workspaceHeaders } from "../../../../composables/api";
import { presentCauseError } from "../../../../lib/errorMessages";
import { Button } from "../../../../components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../../../components/ui/empty";

interface ResolvedRef {
    type: string;
    id: string;
    title: string;
    subtitle: string;
    status: string;
    visibility: string;
    masked: boolean;
    href: string;
}

interface DecisionContextItem {
    id: string;
    title: string;
    summary: string;
    projectKey: string | null;
    status: string;
    visibility: string;
    decidedAt: string | null;
    href: string;
    links: ResolvedRef[];
}

const props = defineProps<{
    workspaceId: string;
    projectKey?: string;
}>();

const { t } = useI18n();
const rows = ref<DecisionContextItem[] | null>(null);
const loading = ref(false);
const error = ref("");

async function load(): Promise<void> {
    const workspace = props.workspaceId.trim();
    if (!workspace) {
        rows.value = [];
        return;
    }
    loading.value = true;
    error.value = "";
    const query = props.projectKey?.trim()
        ? `?projectKey=${encodeURIComponent(props.projectKey.trim())}`
        : "";
    try {
        const next = await request<DecisionContextItem[]>(
            `/workspaces/${encodeURIComponent(workspace)}/refs/decision-context${query}`,
            { headers: workspaceHeaders(workspace) },
        );
        rows.value = (Array.isArray(next) ? next : []).filter((row) => row.status === "effective");
    } catch (cause) {
        rows.value = null;
        error.value = presentCauseError(
            t,
            cause,
            t("sessionSettings.relatedDecisionsLoadFailed"),
        ).copy;
    } finally {
        loading.value = false;
    }
}

watch(
    () => [props.workspaceId, props.projectKey],
    () => void load(),
);

onMounted(() => void load());
</script>

<template>
    <section
        class="rounded-xl border border-border bg-card p-4 text-card-foreground"
        data-testid="decision-context-card"
        :aria-busy="loading"
    >
        <header class="flex items-center gap-2">
            <BookOpenCheck class="size-4 text-muted-foreground" />
            <div>
                <h2 class="text-sm font-semibold">
                    {{ t("sessionSettings.relatedDecisionsTitle") }}
                </h2>
                <p class="text-xs text-muted-foreground">
                    {{ t("sessionSettings.relatedDecisionsDescription") }}
                </p>
            </div>
        </header>

        <p v-if="loading" class="mt-3 flex items-center gap-2 text-xs text-muted-foreground">
            <LoaderCircle class="size-3.5 animate-spin" />
            {{ t("sessionSettings.relatedDecisionsLoading") }}
        </p>
        <div v-else-if="error" class="mt-3 flex items-center justify-between gap-3 text-xs">
            <span role="alert">{{ error }}</span>
            <Button variant="outline" size="sm" @click="load">
                <RefreshCw class="mr-1 size-3.5" />
                {{ t("sessionSettings.relatedDecisionsRetry") }}
            </Button>
        </div>
        <Empty v-else-if="!rows?.length" class="py-4">
            <EmptyHeader>
                <EmptyTitle>{{ t("sessionSettings.relatedDecisionsEmptyTitle") }}</EmptyTitle>
                <EmptyDescription>{{
                    t("sessionSettings.relatedDecisionsEmptyDescription")
                }}</EmptyDescription>
            </EmptyHeader>
        </Empty>
        <ul v-else class="mt-3 space-y-3">
            <li
                v-for="row in rows"
                :key="row.id"
                class="rounded-lg border border-border/70 px-3 py-2"
            >
                <div class="flex items-start justify-between gap-3">
                    <a
                        v-if="row.href"
                        :href="row.href"
                        class="text-sm font-medium underline-offset-4 hover:underline"
                    >
                        {{ row.title }}
                    </a>
                    <span v-else class="text-sm font-medium">{{ row.title }}</span>
                    <span
                        class="shrink-0 rounded-full border border-border px-2 py-0.5 text-[10px]"
                    >
                        {{
                            row.visibility === "private"
                                ? t("sessionSettings.relatedDecisionsVisibilityPrivate")
                                : t("sessionSettings.relatedDecisionsVisibilityWorkspace")
                        }}
                    </span>
                </div>
                <p class="mt-1 whitespace-pre-wrap text-xs text-muted-foreground">
                    {{ row.summary }}
                </p>
                <p v-if="row.projectKey" class="mt-1 font-mono text-[10px] text-muted-foreground">
                    {{ row.projectKey }}
                </p>
                <ul v-if="row.links.length" class="mt-2 flex flex-wrap gap-x-3 gap-y-1">
                    <li v-for="link in row.links" :key="`${link.type}:${link.id}`">
                        <a
                            v-if="link.href"
                            :href="link.href"
                            class="text-xs text-muted-foreground underline underline-offset-4 hover:text-foreground"
                        >
                            {{
                                link.masked
                                    ? t("sessionSettings.relatedDecisionsMasked")
                                    : link.title
                            }}
                        </a>
                        <span v-else class="text-xs text-muted-foreground">
                            {{
                                link.masked
                                    ? t("sessionSettings.relatedDecisionsMasked")
                                    : link.title
                            }}
                        </span>
                    </li>
                </ul>
            </li>
        </ul>
    </section>
</template>
