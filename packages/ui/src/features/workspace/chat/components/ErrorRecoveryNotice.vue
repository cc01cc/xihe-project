<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from "@/components/ui/collapsible";
import type { ErrorRecoveryAction, ErrorRecoveryActionId } from "../../../../lib/errorRecovery";

/**
 * Wave 4 / task-2284: the shared first-screen shape for recoverable chat errors.
 *
 * The visible row only carries what happened, where to click and the executable
 * fallback. The stable code, technical target and raw detail are rendered only after
 * the user expands Technical details.
 */
withDefaults(
    defineProps<{
        testid: string;
        code: string;
        copy: string;
        actions?: ErrorRecoveryAction[];
        alternative?: string | null;
        title?: string | null;
        titleTestid?: string;
        context?: string | null;
        detail?: string | null;
    }>(),
    {
        actions: () => [],
        alternative: null,
        title: null,
        titleTestid: undefined,
        context: null,
        detail: null,
    },
);

const emit = defineEmits<{ action: [id: ErrorRecoveryActionId] }>();

const { t } = useI18n();
</script>

<template>
    <div
        :data-testid="testid"
        role="alert"
        class="rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
    >
        <p v-if="title" :data-testid="titleTestid" class="font-medium">
            {{ title }}
        </p>
        <p :data-testid="`${testid}-copy`" class="font-medium">{{ copy }}</p>
        <p
            v-if="alternative"
            :data-testid="`${testid}-alternative`"
            class="mt-0.5 text-muted-foreground"
        >
            {{ alternative }}
        </p>
        <div v-if="actions.length" class="mt-1.5 flex flex-wrap items-center gap-2">
            <button
                v-for="action in actions"
                :key="action.id"
                type="button"
                :data-testid="`${testid}-action-${action.id}`"
                class="rounded-md px-2 py-1 font-medium transition focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                :class="
                    action.emphasis === 'secondary'
                        ? 'border border-border bg-background text-foreground hover:bg-accent'
                        : 'bg-primary text-primary-foreground hover:bg-primary/90'
                "
                @click="emit('action', action.id)"
            >
                {{ action.label }}
            </button>
        </div>
        <Collapsible>
            <CollapsibleTrigger as-child>
                <button
                    type="button"
                    class="mt-1.5 rounded text-xs text-muted-foreground underline underline-offset-2"
                    :data-testid="`${testid}-detail-toggle`"
                >
                    {{ t("errors.technicalDetail") }}
                </button>
            </CollapsibleTrigger>
            <CollapsibleContent>
                <div class="mt-1 space-y-1 text-muted-foreground">
                    <p>
                        {{ t("errors.errorCodeLabel") }}
                        <code
                            :data-testid="`${testid}-code`"
                            class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px]"
                            >{{ code }}</code
                        >
                    </p>
                    <p v-if="context" :data-testid="`${testid}-context`" class="break-all">
                        {{ context }}
                    </p>
                    <pre
                        v-if="detail"
                        :data-testid="`${testid}-detail-body`"
                        class="max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all"
                        >{{ detail }}</pre>
                </div>
            </CollapsibleContent>
        </Collapsible>
    </div>
</template>
