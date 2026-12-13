<script setup lang="ts">
import { useT } from "@/i18n/useT";
import { Plus, X } from "@lucide/vue";
import { type ErrorPresentation } from "../../lib/errorMessages";
import { Badge } from "../ui/badge";
import { Button } from "../ui/button";
import AgentPrincipalGuardOptIn from "./AgentPrincipalGuardOptIn.vue";
import ErrorBlock from "./AgentPrincipalDetailErrorBlock.vue";

export interface HookAdvisorDraft {
    kind: string;
    on: string[];
}

const HOOK_ADVICE_KIND = "guard";
const HOOK_APPROVAL_EVENT = "approval.requested";
const K = "agentPrincipalDetail." as const;

defineProps<{
    editable: boolean;
    advisors: HookAdvisorDraft[];
    fixedAdviceKind: string;
    fixedAdviceEvent: string;
    adviceReady: boolean;
    hooksSaving: boolean;
    hooksDirty: boolean;
    hooksError: ErrorPresentation | null;
}>();

const emit = defineEmits<{
    "update:advisors": [value: HookAdvisorDraft[]];
    add: [];
    remove: [index: number];
    retry: [];
}>();

const t = useT();

function hookActionLabel(kind: string): string {
    if (kind === HOOK_ADVICE_KIND) return t(`${K}hookActionAdvise`);
    return t(`${K}hookActionUnknown`);
}

function hookEventLabel(action: string): string {
    if (action === HOOK_APPROVAL_EVENT) return t(`${K}hookEventApprovalRequested`);
    return t(`${K}hookEventUnknown`);
}

function hookEventSummary(advisor: HookAdvisorDraft): string {
    if (advisor.on.length === 0) return t(`${K}hookEventUnknown`);
    return advisor.on.map(hookEventLabel).join(" · ");
}
</script>

<template>
    <section data-testid="apd-hooks" class="space-y-2" :data-dirty="hooksDirty">
        <h3 class="text-sm font-medium text-muted-foreground">
            {{ t(`${K}sectionHooks`) }}
        </h3>
        <p class="text-xs leading-5 text-muted-foreground">
            {{ t(`${K}hooksHelp`) }}
        </p>
        <div
            v-if="editable"
            class="space-y-2 rounded-md border border-border px-3 py-2"
            data-testid="apd-hooks-composer"
        >
            <AgentPrincipalGuardOptIn
                :advisors="advisors"
                :advisor-kind="fixedAdviceKind"
                :advisor-event="fixedAdviceEvent"
                :available="adviceReady"
                :busy="hooksSaving"
                @update:advisors="emit('update:advisors', $event)"
            />
            <p class="text-sm" data-testid="apd-hooks-fixed-preview">
                {{
                    t(`${K}hooksSentence`, {
                        event: hookEventLabel(HOOK_APPROVAL_EVENT),
                        action: hookActionLabel(HOOK_ADVICE_KIND),
                    })
                }}
            </p>
            <div class="flex flex-wrap items-center gap-2 text-xs">
                <Badge variant="outline">{{ t(`${K}hookActionAdvise`) }}</Badge>
                <span class="text-muted-foreground" data-testid="apd-hooks-notify-unavailable">
                    {{ t(`${K}hookActionNotifyHuman`) }} ·
                    {{ t(`${K}hookActionNotifyUnavailable`) }}
                </span>
            </div>
            <Button
                type="button"
                variant="outline"
                size="sm"
                data-testid="apd-hooks-add"
                :disabled="!adviceReady || hooksSaving"
                @click="emit('add')"
            >
                <Plus class="size-3.5" aria-hidden="true" />
                {{ t(`${K}hooksAdd`) }}
            </Button>
            <p
                v-if="!adviceReady"
                class="text-xs text-muted-foreground"
                data-testid="apd-hooks-unavailable"
            >
                {{ t(`${K}hooksUnavailable`) }}
            </p>
        </div>
        <p
            v-if="advisors.length === 0"
            class="text-sm text-muted-foreground"
            data-testid="apd-hooks-empty"
        >
            {{ t(`${K}hooksEmpty`) }}
        </p>
        <ul v-else class="space-y-2" data-testid="apd-hooks-list">
            <li
                v-for="(advisor, index) in advisors"
                :key="index"
                class="space-y-2 rounded-md border border-border px-3 py-2 text-sm"
            >
                <div class="flex flex-wrap items-start gap-2">
                    <p class="min-w-0 flex-1" :data-testid="'apd-hooks-sentence-' + index">
                        {{
                            t(`${K}hooksSentence`, {
                                event: hookEventSummary(advisor),
                                action: hookActionLabel(advisor.kind),
                            })
                        }}
                    </p>
                    <Button
                        v-if="editable"
                        type="button"
                        variant="ghost"
                        size="icon"
                        class="shrink-0"
                        :data-testid="'apd-hooks-remove-' + index"
                        :aria-label="t(`${K}hooksRemove`)"
                        @click="emit('remove', index)"
                    >
                        <X class="size-3.5" aria-hidden="true" />
                    </Button>
                </div>
                <details class="text-xs text-muted-foreground">
                    <summary
                        class="cursor-pointer select-none"
                        :data-testid="'apd-hooks-advanced-toggle-' + index"
                    >
                        {{ t(`${K}hooksAdvanced`) }}
                    </summary>
                    <dl
                        class="mt-1 space-y-1 rounded border border-border/60 px-2 py-1"
                        :data-testid="'apd-hooks-raw-' + index"
                    >
                        <div class="flex gap-2">
                            <dt class="shrink-0">{{ t(`${K}hooksRawKind`) }}</dt>
                            <dd class="min-w-0 break-all font-mono">
                                {{ advisor.kind }}
                            </dd>
                        </div>
                        <div class="flex gap-2">
                            <dt class="shrink-0">{{ t(`${K}hooksRawOn`) }}</dt>
                            <dd class="min-w-0 break-all font-mono">
                                {{ advisor.on.join(", ") }}
                            </dd>
                        </div>
                    </dl>
                </details>
            </li>
        </ul>
        <span
            v-if="editable && hooksDirty"
            class="text-xs text-amber-600 dark:text-amber-400"
            data-testid="apd-hooks-unsaved"
        >
            {{ t(`${K}unsaved`) }}
        </span>
        <div v-if="hooksError" class="space-y-2">
            <ErrorBlock :presentation="hooksError" testid="apd-hooks-error" />
            <Button
                v-if="editable"
                type="button"
                variant="outline"
                size="sm"
                data-testid="apd-hooks-retry"
                :disabled="hooksSaving"
                @click="emit('retry')"
            >
                {{ t(`${K}retry`) }}
            </Button>
        </div>
    </section>
</template>
