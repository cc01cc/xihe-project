<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Archive, Download, Save } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";
import { Textarea } from "../../../components/ui/textarea";
import type { ErrorPresentation } from "../../../lib/errorMessages";

defineProps<{
    title: string;
    body: string;
    ttlDays: number;
    revision: number;
    saving: boolean;
    archiving: boolean;
    dirty: boolean;
    archivingConfirmed: boolean;
    error: ErrorPresentation | null;
}>();

const emit = defineEmits<{
    "update:title": [value: string];
    "update:body": [value: string];
    "update:ttlDays": [value: number];
    save: [];
    archive: [];
    "cancel-archive": [];
    export: [];
}>();

const { t } = useI18n();
const TTL_OPTIONS = [3, 7, 14] as const;
</script>

<template>
    <section class="flex min-w-0 flex-col gap-4 rounded-xl border bg-card p-4 sm:p-5">
        <div class="flex flex-wrap items-end justify-between gap-3">
            <div class="min-w-0 flex-1">
                <label
                    for="scratchpad-title"
                    class="mb-1 block text-xs font-medium text-muted-foreground"
                >
                    {{ t("workspaceNav.scratchpadPage.titleLabel") }}
                </label>
                <Input
                    id="scratchpad-title"
                    :model-value="title"
                    maxlength="200"
                    data-testid="scratchpad-title"
                    @update:model-value="emit('update:title', String($event))"
                />
            </div>
            <div class="w-40">
                <label
                    for="scratchpad-ttl"
                    class="mb-1 block text-xs font-medium text-muted-foreground"
                >
                    {{ t("workspaceNav.scratchpadPage.ttlLabel") }}
                </label>
                <Select
                    :model-value="String(ttlDays)"
                    :disabled="saving"
                    @update:model-value="emit('update:ttlDays', Number($event))"
                >
                    <SelectTrigger id="scratchpad-ttl" class="w-full" data-testid="scratchpad-ttl">
                        <SelectValue />
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem v-for="days in TTL_OPTIONS" :key="days" :value="String(days)">
                            {{ t("workspaceNav.scratchpadPage.ttlOption", { days }) }}
                        </SelectItem>
                    </SelectContent>
                </Select>
            </div>
        </div>

        <div>
            <label
                for="scratchpad-body"
                class="mb-1 block text-xs font-medium text-muted-foreground"
            >
                {{ t("workspaceNav.scratchpadPage.bodyLabel") }}
            </label>
            <Textarea
                id="scratchpad-body"
                :model-value="body"
                class="min-h-[22rem] resize-y font-mono text-sm"
                :placeholder="t('workspaceNav.scratchpadPage.bodyPlaceholder')"
                :disabled="saving"
                data-testid="scratchpad-body-input"
                @update:model-value="emit('update:body', String($event))"
            />
            <p class="mt-2 text-xs text-muted-foreground">
                {{ t("workspaceNav.scratchpadPage.fullSaveHint") }}
            </p>
        </div>

        <div
            v-if="error"
            class="rounded-lg border border-destructive/40 px-3 py-2 text-sm text-destructive"
            role="alert"
            data-testid="scratchpad-write-error"
        >
            {{ error.copy }}
        </div>

        <div class="flex flex-wrap items-center justify-between gap-3 border-t pt-4">
            <span class="text-xs text-muted-foreground">
                {{ t("workspaceNav.scratchpadPage.revision", { revision }) }}
            </span>
            <div class="flex flex-wrap items-center gap-2">
                <Button
                    variant="outline"
                    :disabled="saving"
                    data-testid="scratchpad-export"
                    @click="emit('export')"
                >
                    <Download class="mr-2 size-4" aria-hidden="true" />
                    {{ t("workspaceNav.scratchpadPage.export") }}
                </Button>
                <Button
                    variant="destructive"
                    :disabled="saving || archiving"
                    data-testid="scratchpad-archive"
                    @click="emit('archive')"
                >
                    <Archive class="mr-2 size-4" aria-hidden="true" />
                    {{
                        archivingConfirmed
                            ? t("workspaceNav.scratchpadPage.confirmArchive")
                            : t("workspaceNav.scratchpadPage.archive")
                    }}
                </Button>
                <Button
                    v-if="archivingConfirmed"
                    variant="ghost"
                    data-testid="scratchpad-cancel-archive"
                    @click="emit('cancel-archive')"
                >
                    {{ t("workspaceNav.scratchpadPage.keepNotebook") }}
                </Button>
                <Button
                    :disabled="saving || !dirty"
                    data-testid="scratchpad-save"
                    @click="emit('save')"
                >
                    <Save class="mr-2 size-4" aria-hidden="true" />
                    {{
                        saving
                            ? t("workspaceNav.scratchpadPage.saving")
                            : t("workspaceNav.scratchpadPage.save")
                    }}
                </Button>
            </div>
        </div>
    </section>
</template>
