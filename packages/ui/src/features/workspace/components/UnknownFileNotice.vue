<script setup lang="ts">
import { apiRaw } from "../../../composables/api";
import { Copy, Download, FileQuestion } from "@lucide/vue";

const props = defineProps<{
    fileId?: string;
    fileName: string;
    filePath: string;
}>();

function copyPath() {
    navigator.clipboard.writeText(props.filePath);
}

async function download() {
    // A workspace path is not a CP-hosted fileId; only download when the caller
    // supplies the logical fileId from the files table.
    if (!props.fileId) return;
    const url = `/api/v1/files/${encodeURIComponent(props.fileId)}`;
    const response = await apiRaw(url),
        blobUrl = URL.createObjectURL(await response.blob());
    const a = document.createElement("a");
    a.href = blobUrl;
    a.download = props.fileName;
    a.click();
    URL.revokeObjectURL(blobUrl);
}
</script>

<template>
    <div
        data-testid="workspace-unknown-file"
        class="flex flex-col items-center justify-center gap-3 p-8 h-full"
    >
        <FileQuestion class="size-12 text-muted-foreground" aria-hidden="true" />
        <p class="text-sm text-muted-foreground">
            Cannot preview <span class="font-mono font-medium text-foreground">{{ fileName }}</span>
        </p>
        <div class="flex gap-2 mt-2">
            <button
                v-if="fileId"
                class="px-3 py-1.5 text-xs rounded bg-primary text-primary-foreground hover:opacity-90 flex items-center gap-1"
                @click="download"
            >
                <Download class="size-3.5" aria-hidden="true" />
                Download
            </button>
            <button
                class="px-3 py-1.5 text-xs rounded border hover:bg-accent flex items-center gap-1"
                @click="copyPath"
            >
                <Copy class="size-3.5" aria-hidden="true" />
                Copy Path
            </button>
        </div>
    </div>
</template>
