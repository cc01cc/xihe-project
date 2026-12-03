<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { ChevronRight, LoaderCircle, MessageSquarePlus } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../components/ui/collapsible";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../../components/ui/empty";
import { formatDateTime } from "../../../lib/dateFormat";
import { presentCauseError, type ErrorPresentation } from "../../../lib/errorMessages";
import { useSessionStore } from "../../../stores/session";
import type { Session } from "../../../types";

const props = defineProps<{ workspaceId: string }>();
const emit = defineEmits<{ open: [sessionId: string]; new: [] }>();
const { t } = useI18n();
const sessionStore = useSessionStore();
const loading = ref(false);
const error = ref<ErrorPresentation | null>(null);

const live = computed(() =>
    sessionStore.sessions.filter((session) => session.workspaceId === props.workspaceId),
);
const cached = computed(() => sessionStore.sessionsByWorkspace[props.workspaceId] ?? []);
const defaultSessionTitle = computed(() => t("workspace.sessionDefaultTitle"));
const sessions = computed<Session[]>(() => {
    const source = live.value.length > 0 ? live.value : cached.value;
    return [...source]
        .filter((session) => !session.kind || session.kind !== "SPAWN")
        .sort((left, right) => (right.updatedAt || "").localeCompare(left.updatedAt || ""));
});
/**
 * Both the API normalizer and the store materialize a missing title as the literal
 * `"Untitled"` (the CP uses the same sentinel). That wire sentinel is not a product title:
 * render the localized default in every locale so a Chinese UI never shows English text.
 * A user-authored title that happens to be `"Untitled"` is indistinguishable on this wire,
 * so this view treats the sentinel as "missing" by design.
 */
const sessionTitle = (session: Session): string => {
    const title = session.title?.trim();
    return title && title !== "Untitled" ? title : defaultSessionTitle.value;
};

async function load(): Promise<void> {
    if (!props.workspaceId) return;
    loading.value = true;
    error.value = null;
    try {
        await sessionStore.loadWorkspaceSessions(props.workspaceId, true);
    } catch (cause) {
        error.value = presentCauseError(t, cause, t("workspace.sessionsIndexLoadFailed"));
    } finally {
        loading.value = false;
    }
}

onMounted(load);
watch(() => props.workspaceId, load);
</script>

<template>
    <section
        class="mx-auto flex w-full max-w-4xl flex-col gap-5 p-4 sm:p-6"
        data-testid="workspace-sessions-index"
    >
        <header class="flex flex-wrap items-start justify-between gap-3">
            <div class="min-w-0">
                <h1 class="text-lg font-semibold">{{ t("workspaceNav.sessionsIndex") }}</h1>
                <p class="mt-1 text-sm text-muted-foreground">
                    {{ t("workspace.sessionsIndexDescription") }}
                </p>
            </div>
            <Button size="sm" data-testid="sessions-index-new" @click="emit('new')">
                <MessageSquarePlus class="size-4" aria-hidden="true" />
                {{ t("sidebar.newChat") }}
            </Button>
        </header>

        <div v-if="loading" class="flex items-center gap-2 text-sm text-muted-foreground">
            <LoaderCircle class="size-4 animate-spin" aria-hidden="true" />
            {{ t("sidebar.groupSessionsLoading") }}
        </div>
        <div
            v-else-if="error"
            class="flex flex-col gap-2 text-sm text-destructive"
            role="alert"
        >
            <p>{{ error.copy }}</p>
            <Collapsible v-if="error.code || error.technicalDetail">
                <CollapsibleTrigger as-child>
                    <button
                        type="button"
                        data-testid="sessions-index-error-detail-toggle"
                        class="w-fit rounded text-xs text-muted-foreground underline underline-offset-2"
                    >
                        {{ t("errors.technicalDetail") }}
                    </button>
                </CollapsibleTrigger>
                <CollapsibleContent>
                    <p v-if="error.code" class="mt-1 text-xs text-muted-foreground">
                        {{ t("errors.errorCodeLabel") }}
                        <code
                            class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                            >{{ error.code }}</code
                        >
                    </p>
                    <pre
                        v-if="error.technicalDetail"
                        class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                        >{{ error.technicalDetail }}</pre
                    >
                </CollapsibleContent>
            </Collapsible>
            <Button variant="outline" size="sm" @click="load">
                {{ t("common.retry") }}
            </Button>
        </div>
        <Empty v-else-if="sessions.length === 0" data-testid="sessions-index-empty">
            <EmptyHeader>
                <EmptyTitle>{{ t("sidebar.emptyNoSession.title") }}</EmptyTitle>
                <EmptyDescription>{{ t("workspace.sessionsIndexEmptyDesc") }}</EmptyDescription>
            </EmptyHeader>
        </Empty>
        <ul v-else class="overflow-hidden rounded-lg border border-border bg-card">
            <li
                v-for="session in sessions"
                :key="session.id"
                class="border-b border-border last:border-b-0"
            >
                <button
                    type="button"
                    class="flex w-full items-center gap-3 px-4 py-3 text-left transition-colors hover:bg-muted focus-visible:bg-muted focus-visible:outline-none"
                    :data-testid="`sessions-index-item-${session.id}`"
                    :aria-label="sessionTitle(session)"
                    @click="emit('open', session.id)"
                >
                    <span
                        class="flex size-8 shrink-0 items-center justify-center rounded-md bg-muted"
                    >
                        <MessageSquarePlus
                            class="size-4 text-muted-foreground"
                            aria-hidden="true"
                        />
                    </span>
                    <span class="min-w-0 flex-1">
                        <span class="block truncate text-sm font-medium">{{
                            sessionTitle(session)
                        }}</span>
                        <span class="mt-0.5 block text-xs text-muted-foreground">
                            {{
                                t("workspace.sessionsIndexUpdated", {
                                    time: formatDateTime(
                                        session.updatedAt,
                                        t("workspace.overviewSessionTimeUnknown"),
                                    ),
                                })
                            }}
                        </span>
                    </span>
                    <ChevronRight
                        class="size-4 shrink-0 text-muted-foreground"
                        aria-hidden="true"
                    />
                </button>
            </li>
        </ul>
    </section>
</template>
