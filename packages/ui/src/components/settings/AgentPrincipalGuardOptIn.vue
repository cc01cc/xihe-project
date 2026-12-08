<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { Switch } from "../ui/switch";

/**
 * task-1921: explicit opt-in for the decision-guard advice surface.
 *
 * <p>The hooks document has no session/workspace/instance scope field and no DECIDE_ON_BEHALF
 * action. This component therefore shows exactly what the write can do (one fixed ADVISE pair)
 * instead of inventing a range selector or a "full proxy" switch.</p>
 */
type Advisor = { kind: string; on: string[] };

const props = defineProps<{
    advisors: Advisor[];
    advisorKind: string;
    advisorEvent: string;
    available: boolean;
    busy: boolean;
}>();

const emit = defineEmits<{
    "update:advisors": [value: Advisor[]];
}>();

const { t } = useI18n();
const K = "agentPrincipalDetail.";
const enabled = computed(() =>
    props.advisors.some((advisor) => advisor.kind === props.advisorKind),
);

function toggle(value: boolean) {
    if (!props.available || props.busy) return;
    if (value) {
        if (enabled.value) return;
        emit("update:advisors", [
            ...props.advisors,
            { kind: props.advisorKind, on: [props.advisorEvent] },
        ]);
        return;
    }
    emit(
        "update:advisors",
        props.advisors.filter((advisor) => advisor.kind !== props.advisorKind),
    );
}
</script>

<template>
    <div class="space-y-2" data-testid="apd-hooks-guard-optin-panel">
        <div class="flex flex-wrap items-start justify-between gap-3">
            <div class="min-w-0 space-y-1">
                <p class="text-sm font-medium">{{ t(K + "hooksGuardOptInTitle") }}</p>
                <p class="text-xs leading-5 text-muted-foreground">
                    {{ t(K + "hooksGuardOptInHint") }}
                </p>
            </div>
            <Switch
                :model-value="enabled"
                :disabled="!available || busy"
                :aria-label="t(K + 'hooksGuardOptInAria')"
                data-testid="apd-hooks-guard-optin"
                @update:model-value="toggle"
            />
        </div>
        <dl
            class="grid gap-1 rounded border border-border/60 px-2 py-1 text-xs"
            data-testid="apd-hooks-scope-actions"
        >
            <div class="flex gap-2">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t(K + "hooksGuardScopeLabel") }}
                </dt>
                <dd>{{ t(K + "hooksGuardScopeValue") }}</dd>
            </div>
            <div class="flex gap-2">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t(K + "hooksGuardActionLabel") }}
                </dt>
                <dd>{{ t(K + "hooksGuardActionValue") }}</dd>
            </div>
        </dl>
        <p class="text-xs text-muted-foreground" data-testid="apd-hooks-decide-excluded">
            {{ t(K + "hooksGuardDecideExcluded") }}
        </p>
    </div>
</template>
