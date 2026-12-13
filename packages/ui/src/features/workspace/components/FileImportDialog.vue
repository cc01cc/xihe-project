<script setup lang="ts">
import { computed, ref } from "vue";
import { Check, Upload, X } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import Dialog from "../../../components/ui/dialog/Dialog.vue";
import DialogContent from "../../../components/ui/dialog/DialogContent.vue";
import DialogTitle from "../../../components/ui/dialog/DialogTitle.vue";
import { useWorkspaceStore } from "../stores/workspace";
import { useT } from "@/i18n/useT";
import { formatFileSize } from "../../../lib/fileSize";
import { validateField } from "../../../lib/formValidation";

const t = useT();

const ws = useWorkspaceStore(),
    targetDir = ref(""),
    isDragOver = ref(false),
    splitPreference = ref(true);
const fileInput = ref<HTMLInputElement | null>(null);

/**
 * 目标目录可选（空 = 传到当前目录）：走通用 `text.optional.long`（禁控制字符 + ≤2000）。
 * `splitPreference` 是可选布尔勾选，规则族没有布尔档，**不接入**（见汇报缺口）。
 */
const tried = ref(false);
const targetDirValidation = computed(() =>
    validateField("text.optional.long", targetDir.value, { touched: tried.value }),
);
/**
 * 可选布尔开关（是否自动拆分大 PDF）：显式投影 "true"/"false" 走 boolean.required 的类型判据，
 * 只要求「是个布尔」、不引入「必须勾选」的语义（勾/不勾都合法）。
 */
const splitPreferenceValidation = computed(() =>
    validateField("boolean.required", splitPreference.value ? "true" : "false", {
        touched: tried.value,
    }),
);

const hasLargePdf = ref(false);

function handleFileChange(e: Event) {
    const input = e.target as HTMLInputElement;
    if (input.files) {
        ws.addToUploadQueue(Array.from(input.files));
        checkLargePdf();
    }
}

function handleDrop(e: DragEvent) {
    isDragOver.value = false;
    if (e.dataTransfer?.files) {
        ws.addToUploadQueue(Array.from(e.dataTransfer.files));
        checkLargePdf();
    }
}

function checkLargePdf() {
    hasLargePdf.value = ws.uploadQueue.some(
        (item) => item.name.toLowerCase().endsWith(".pdf") && item.size > 10 * 1024 * 1024,
    );
}

function removeItem(index: number) {
    ws.removeFromUploadQueue(index);
    checkLargePdf();
}

async function handleImport() {
    tried.value = true;
    if (targetDirValidation.value.submitDisabled) return;
    await ws.executeUpload(
        targetDir.value,
        splitPreference.value,
        ws.activeFileRootId ?? ws.activeDirRootId ?? ws.defaultWorkingRootId ?? undefined,
    );
    if (!ws.uploadQueue.some((item) => item.status === "error")) {
        ws.closeImportDialog();
    }
}

function handleCancel() {
    ws.closeImportDialog();
}
</script>

<template>
    <Dialog :open="ws.showImportDialog" @update:open="(open) => !open && ws.closeImportDialog()">
        <DialogContent
            width="form"
            data-testid="workspace-import-dialog"
            :show-close-button="false"
            class="gap-0 max-h-[calc(100vh-2rem)] overflow-y-auto rounded-xl border bg-card p-6 shadow-lg"
        >
            <DialogTitle class="mb-4 text-lg font-semibold">
                {{ t("files.importTitle") }}
            </DialogTitle>
            <div
                class="border-2 border-dashed rounded-lg p-8 text-center cursor-pointer transition-colors"
                :class="
                    isDragOver
                        ? 'border-primary bg-primary/5'
                        : 'border-muted-foreground/20 hover:border-muted-foreground/40'
                "
                @dragover.prevent="isDragOver = true"
                @dragleave="isDragOver = false"
                @drop.prevent="handleDrop"
                @click="fileInput?.click()"
            >
                <Upload class="mx-auto mb-2 size-8 text-muted-foreground" aria-hidden="true" />
                <p class="text-sm text-muted-foreground">{{ t("files.importDropHint") }}</p>
            </div>

            <input ref="fileInput" type="file" multiple class="hidden" @change="handleFileChange" />

            <div v-if="ws.uploadQueue.length > 0" class="mt-4 space-y-1 max-h-40 overflow-y-auto">
                <div
                    v-for="(item, i) in ws.uploadQueue"
                    :key="i"
                    class="flex items-center gap-2 px-2 py-1 text-xs rounded bg-muted/50"
                >
                    <span class="truncate flex-1">{{ item.name }}</span>
                    <span class="text-muted-foreground">{{ formatFileSize(item.size) }}</span>
                    <Check
                        v-if="item.status === 'done'"
                        class="size-3 text-green-600"
                        aria-hidden="true"
                    />
                    <X
                        v-else-if="item.status === 'error'"
                        class="size-3 text-destructive"
                        :title="item.error"
                        aria-hidden="true"
                    />
                    <LoaderCircle
                        v-else-if="item.status === 'uploading'"
                        class="size-3"
                        aria-hidden="true"
                    />
                    <button
                        class="p-0.5 hover:text-destructive"
                        :aria-label="t('common.removeFile')"
                        @click="removeItem(i)"
                    >
                        <X class="size-3" aria-hidden="true" />
                    </button>
                </div>
            </div>

            <div class="mt-2">
                <label class="text-xs text-muted-foreground">{{
                    t("files.importTargetDir")
                }}</label>
                <input
                    v-model="targetDir"
                    data-form-field="text.optional.long"
                    class="w-full mt-1 px-2 py-1 text-sm rounded border bg-background"
                    :placeholder="t('files.importTargetDirPlaceholder')"
                />
                <p
                    v-if="targetDirValidation.showError"
                    class="text-xs text-destructive"
                    data-testid="import-target-dir-error"
                >
                    {{ t(targetDirValidation.primaryIssue!.messageKey) }}
                </p>
            </div>

            <div v-if="hasLargePdf" class="mt-2 flex items-center gap-2 text-xs">
                <input
                    id="split-pdf"
                    v-model="splitPreference"
                    data-form-field="boolean.required"
                    type="checkbox"
                    class="accent-primary"
                />
                <label for="split-pdf" class="text-muted-foreground">
                    {{ t("files.importAutoSplitPdf") }}
                </label>
            </div>

            <p
                v-if="splitPreferenceValidation.showError"
                class="text-xs text-destructive"
                data-testid="import-split-preference-error"
            >
                {{ t(splitPreferenceValidation.primaryIssue!.messageKey) }}
            </p>

            <div class="flex justify-end gap-2 mt-4">
                <button
                    class="px-3 py-1.5 text-sm rounded border hover:bg-accent"
                    @click="handleCancel"
                >
                    {{ t("common.cancel") }}
                </button>
                <button
                    class="px-3 py-1.5 text-sm rounded bg-primary text-primary-foreground hover:opacity-90 disabled:opacity-50"
                    :disabled="
                        ws.uploadQueue.length === 0 ||
                        targetDirValidation.submitDisabled ||
                        splitPreferenceValidation.submitDisabled
                    "
                    @click="handleImport"
                >
                    {{ t("files.importAction") }}
                </button>
            </div>
        </DialogContent>
    </Dialog>
</template>
