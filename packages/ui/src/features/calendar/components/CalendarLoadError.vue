<script setup lang="ts">
import { useI18n } from "vue-i18n";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../components/ui/collapsible";
import { Button } from "../../../components/ui/button";
import type { ErrorPresentation } from "../../../lib/errorMessages";

defineProps<{
    error: ErrorPresentation;
}>();
const emit = defineEmits<{
    retry: [];
}>();
const { t } = useI18n();
</script>

<template>
    <div
        class="flex items-center gap-2 text-sm text-destructive"
        role="alert"
        data-testid="calendar-error"
    >
        <div class="min-w-0">
            <p>{{ t("workspaceNav.calendarPage.loadFailed") }}</p>
            <p
                v-if="error.copy !== t('workspaceNav.calendarPage.loadFailed')"
                class="mt-0.5 text-xs"
            >
                {{ error.copy }}
            </p>
            <Collapsible v-if="error.code || error.technicalDetail">
                <CollapsibleTrigger as-child>
                    <button
                        type="button"
                        class="mt-1 rounded text-xs text-muted-foreground underline underline-offset-2"
                        data-testid="calendar-error-detail-toggle"
                    >
                        {{ t("errors.technicalDetail") }}
                    </button>
                </CollapsibleTrigger>
                <CollapsibleContent>
                    <p
                        v-if="error.code"
                        class="mt-1 text-xs text-muted-foreground"
                        data-testid="calendar-error-code"
                    >
                        {{ t("errors.errorCodeLabel") }}
                        <code
                            class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                            >{{ error.code }}</code
                        >
                    </p>
                    <pre
                        v-if="error.technicalDetail"
                        class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                        data-testid="calendar-error-detail-body"
                        >{{ error.technicalDetail }}</pre>
                </CollapsibleContent>
            </Collapsible>
        </div>
        <Button variant="outline" size="sm" @click="emit('retry')">{{ t("common.retry") }}</Button>
    </div>
</template>
