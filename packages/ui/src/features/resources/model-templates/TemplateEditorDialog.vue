<script setup lang="ts">
import { ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import Dialog from "@/components/ui/dialog/Dialog.vue";
import DialogContent from "@/components/ui/dialog/DialogContent.vue";
import DialogDescription from "@/components/ui/dialog/DialogDescription.vue";
import DialogHeader from "@/components/ui/dialog/DialogHeader.vue";
import DialogTitle from "@/components/ui/dialog/DialogTitle.vue";
import ContextTemplatesPanel from "@/components/settings/ContextTemplatesPanel.vue";
import { request } from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { readTemplateConfig } from "../../../services/apiRequestTemplates";

const props = defineProps<{
    open: boolean;
    layer: "instance" | "user";
    initialTemplateId?: string | null;
    initialVersion?: number | null;
}>();

const emit = defineEmits<{
    close: [];
    saved: [];
}>();

const { t } = useI18n();
const entries = ref<Record<string, string>>({});
const loading = ref(false);
const loadFailed = ref(false);
const saving = ref(false);
const dirty = ref(false);
const discardArmed = ref(false);
let generation = 0;

watch(
    () => props.open,
    async (open) => {
        if (!open) return;
        const token = ++generation;
        loading.value = true;
        loadFailed.value = false;
        entries.value = {};
        dirty.value = false;
        discardArmed.value = false;
        try {
            const loaded = await readTemplateConfig(props.layer);
            if (token !== generation) return;
            entries.value = loaded;
        } catch (cause) {
            if (token !== generation) return;
            logger.warn("Model request template editor load failed", cause);
            loadFailed.value = true;
        } finally {
            if (token === generation) loading.value = false;
        }
    },
    { immediate: true },
);

async function submit(next: Record<string, string>): Promise<void> {
    saving.value = true;
    try {
        await request(`/config/${props.layer}/model-config`, {
            method: "PUT",
            body: JSON.stringify(next),
        });
        dirty.value = false;
        emit("saved");
    } finally {
        saving.value = false;
    }
}

function close(): void {
    if (saving.value) return;
    if (dirty.value && !discardArmed.value) {
        discardArmed.value = true;
        return;
    }
    emit("close");
}

function onDirty(value: boolean): void {
    dirty.value = value;
    if (!value) discardArmed.value = false;
}
</script>

<template>
    <Dialog :open="open" @update:open="(value: boolean) => !value && close()">
        <DialogContent
            width="workbench"
            data-testid="model-template-editor-dialog"
            class="max-h-[90vh] overflow-y-auto"
        >
            <DialogHeader>
                <DialogTitle>{{ t("resources.modelTemplates.editorTitle") }}</DialogTitle>
                <DialogDescription>
                    {{ t("resources.modelTemplates.editorDescription") }}
                </DialogDescription>
            </DialogHeader>

            <p v-if="loading" data-testid="model-template-editor-loading" class="text-sm">
                {{ t("resources.modelTemplates.editorLoading") }}
            </p>
            <p
                v-else-if="loadFailed"
                role="alert"
                data-testid="model-template-editor-error"
                class="text-sm text-destructive"
            >
                {{ t("resources.modelTemplates.editorLoadFailed") }}
            </p>
            <ContextTemplatesPanel
                v-else
                :key="`${layer}-${initialTemplateId ?? ''}-${initialVersion ?? ''}`"
                :entries="entries"
                :saving="saving"
                :layer="layer"
                :initial-template-id="initialTemplateId ?? null"
                :initial-version="initialVersion ?? null"
                :submit="submit"
                @dirty="onDirty"
            />

            <p
                v-if="dirty && !saving"
                data-testid="model-template-editor-dirty"
                class="text-xs text-muted-foreground"
            >
                {{
                    discardArmed
                        ? t("resources.modelTemplates.editorDiscardConfirm")
                        : t("resources.modelTemplates.editorDirty")
                }}
            </p>
        </DialogContent>
    </Dialog>
</template>
