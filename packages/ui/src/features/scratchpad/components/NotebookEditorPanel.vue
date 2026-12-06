<script setup lang="ts">
import { ref } from "vue";
import { useI18n } from "vue-i18n";
import { Save, Trash2 } from "@lucide/vue";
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

const props = defineProps<{
    revision: number;
    ttlDays: number;
    appendDraft: string;
    replaceDraft: string;
    replaceStart: number;
    replaceEnd: number;
    writing: false | "append" | "replace" | "clear" | "import";
    clearConfirmation: boolean;
    error: ErrorPresentation | null;
    closed: boolean;
}>();

const emit = defineEmits<{
    "update:ttlDays": [value: number];
    "update:appendDraft": [value: string];
    "update:replaceDraft": [value: string];
    "update:replaceStart": [value: number];
    "update:replaceEnd": [value: number];
    append: [];
    replace: [];
    clear: [];
    cancelClear: [];
    import: [fileId: string];
    close: [];
    reopen: [];
}>();

const { t } = useI18n();
const TTL_OPTIONS = [3, 7, 14] as const;
const importFileId = ref("");

function submitImport(): void {
    emit("import", importFileId.value);
    importFileId.value = "";
}
</script>

<template>
    <section class="flex min-w-0 flex-col gap-4 rounded-xl border bg-card p-4 sm:p-5">
        <button
            v-if="props.closed"
            type="button"
            class="flex items-center justify-between gap-3 rounded-lg border p-3 text-left text-sm hover:bg-muted"
            data-testid="scratchpad-reopen-editor"
            @click="emit('reopen')"
        >
            <span class="font-medium">{{ t("workspaceNav.scratchpadPage.rememberedTitle") }}</span>
            <span class="text-xs text-muted-foreground">
                {{ t("workspaceNav.scratchpadPage.reopenEditor") }}
            </span>
        </button>
        <template v-else>
            <div class="flex flex-wrap items-end justify-between gap-3">
                <div>
                    <h2 class="text-base font-semibold">
                        {{ t("workspaceNav.scratchpadPage.editorTitle") }}
                    </h2>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ t("workspaceNav.scratchpadPage.editorHint") }}
                    </p>
                </div>
                <div class="flex items-end gap-2">
                    <div class="w-40">
                        <label
                            for="scratchpad-ttl"
                            class="mb-1 block text-xs font-medium text-muted-foreground"
                        >
                            {{ t("workspaceNav.scratchpadPage.ttlLabel") }}
                        </label>
                        <Select
                            :model-value="String(props.ttlDays)"
                            :disabled="Boolean(props.writing)"
                            @update:model-value="emit('update:ttlDays', Number($event))"
                        >
                            <SelectTrigger
                                id="scratchpad-ttl"
                                class="w-full"
                                data-testid="scratchpad-ttl"
                            >
                                <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem
                                    v-for="days in TTL_OPTIONS"
                                    :key="days"
                                    :value="String(days)"
                                >
                                    {{ t("workspaceNav.scratchpadPage.ttlOption", { days }) }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                    </div>
                    <Button
                        variant="ghost"
                        size="sm"
                        data-testid="scratchpad-close-editor"
                        @click="emit('close')"
                    >
                        {{ t("workspaceNav.scratchpadPage.remember") }}
                    </Button>
                </div>
            </div>

            <Textarea
                :model-value="props.appendDraft"
                class="min-h-52 resize-y font-mono text-sm"
                :placeholder="t('workspaceNav.scratchpadPage.appendPlaceholder')"
                :disabled="Boolean(props.writing)"
                data-testid="scratchpad-append-input"
                @update:model-value="emit('update:appendDraft', String($event))"
            />
            <div class="flex flex-wrap items-center justify-between gap-2">
                <p class="text-xs text-muted-foreground">
                    {{ t("workspaceNav.scratchpadPage.appendHint") }}
                </p>
                <Button
                    :disabled="Boolean(props.writing) || !props.appendDraft.trim()"
                    data-testid="scratchpad-append"
                    @click="emit('append')"
                >
                    <Save class="mr-2 size-4" aria-hidden="true" />
                    {{
                        props.writing === "append"
                            ? t("workspaceNav.scratchpadPage.appending")
                            : t("workspaceNav.scratchpadPage.append")
                    }}
                </Button>
            </div>

            <div class="border-t pt-4">
                <h3 class="text-sm font-semibold">
                    {{ t("workspaceNav.scratchpadPage.replaceTitle") }}
                </h3>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ t("workspaceNav.scratchpadPage.replaceHint") }}
                </p>
                <div class="mt-3 grid gap-2 sm:grid-cols-2">
                    <label class="text-xs text-muted-foreground">
                        {{ t("workspaceNav.scratchpadPage.startLine") }}
                        <Input
                            :model-value="props.replaceStart"
                            type="number"
                            min="1"
                            class="mt-1"
                            :disabled="Boolean(props.writing)"
                            data-testid="scratchpad-replace-start"
                            @update:model-value="emit('update:replaceStart', Number($event))"
                        />
                    </label>
                    <label class="text-xs text-muted-foreground">
                        {{ t("workspaceNav.scratchpadPage.endLine") }}
                        <Input
                            :model-value="props.replaceEnd"
                            type="number"
                            min="0"
                            class="mt-1"
                            :disabled="Boolean(props.writing)"
                            data-testid="scratchpad-replace-end"
                            @update:model-value="emit('update:replaceEnd', Number($event))"
                        />
                    </label>
                </div>
                <Textarea
                    :model-value="props.replaceDraft"
                    class="mt-2 min-h-28 resize-y font-mono text-sm"
                    :placeholder="t('workspaceNav.scratchpadPage.replacePlaceholder')"
                    :disabled="Boolean(props.writing)"
                    data-testid="scratchpad-replace-input"
                    @update:model-value="emit('update:replaceDraft', String($event))"
                />
                <div class="mt-2 flex justify-end">
                    <Button
                        variant="outline"
                        :disabled="Boolean(props.writing)"
                        data-testid="scratchpad-replace"
                        @click="emit('replace')"
                    >
                        {{
                            props.writing === "replace"
                                ? t("workspaceNav.scratchpadPage.replacing")
                                : t("workspaceNav.scratchpadPage.replace")
                        }}
                    </Button>
                </div>
            </div>

            <div class="border-t pt-4">
                <h3 class="text-sm font-semibold">
                    {{ t("workspaceNav.scratchpadPage.importTitle") }}
                </h3>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ t("workspaceNav.scratchpadPage.importHint") }}
                </p>
                <div class="mt-2 flex flex-wrap gap-2">
                    <Input
                        v-model="importFileId"
                        class="min-w-0 flex-1"
                        :placeholder="t('workspaceNav.scratchpadPage.importPlaceholder')"
                        :disabled="Boolean(props.writing)"
                        data-testid="scratchpad-import-input"
                    />
                    <Button
                        variant="outline"
                        :disabled="Boolean(props.writing) || !importFileId.trim()"
                        data-testid="scratchpad-import"
                        @click="submitImport"
                    >
                        {{
                            props.writing === "import"
                                ? t("workspaceNav.scratchpadPage.importing")
                                : t("workspaceNav.scratchpadPage.import")
                        }}
                    </Button>
                </div>
            </div>

            <div
                v-if="props.error"
                class="rounded-lg border border-destructive/40 px-3 py-2 text-sm text-destructive"
                role="alert"
                data-testid="scratchpad-write-error"
            >
                {{ props.error.copy }}
            </div>

            <div class="flex flex-wrap items-center justify-between gap-3 border-t pt-4">
                <div class="flex flex-wrap items-center gap-2">
                    <Button
                        variant="destructive"
                        :disabled="Boolean(props.writing)"
                        data-testid="scratchpad-clear"
                        @click="emit('clear')"
                    >
                        <Trash2 class="mr-2 size-4" aria-hidden="true" />
                        {{
                            props.clearConfirmation
                                ? t("workspaceNav.scratchpadPage.confirmClear")
                                : t("workspaceNav.scratchpadPage.clear")
                        }}
                    </Button>
                    <Button
                        v-if="props.clearConfirmation"
                        variant="ghost"
                        :disabled="Boolean(props.writing)"
                        data-testid="scratchpad-cancel-clear"
                        @click="emit('cancelClear')"
                    >
                        {{ t("workspaceNav.scratchpadPage.keepNotebook") }}
                    </Button>
                </div>
                <p class="text-xs text-muted-foreground">
                    {{ t("workspaceNav.scratchpadPage.revision", { revision: props.revision }) }}
                </p>
            </div>
        </template>
    </section>
</template>
