<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { FileText } from "@lucide/vue";
import { formatFileSize } from "../../../../../lib/fileSize";

/**
 * composer 已选附件预览条（含上传失败的重试 / 移除）。
 * 来源：InputArea.vue（task-1584 结构拆分，模板与 testid 原样搬迁，无行为变更）。
 *
 * task-1814：64×64 空白方块只在图片有 object URL 时才有信息量；非图片类型只剩一个
 * 被截断的文件名。改为「类型图标 + 全名（可 hover）+ 类型/大小 + 常驻删除」的紧凑条目，
 * 图片仍用缩略图，但不再用固定方块承载文字。
 */
defineProps<{
    attachments: File[];
    attachmentErrors: Record<string, string>;
    objectUrl: (file: File) => string;
}>();

const emit = defineEmits<{
    retry: [];
    remove: [index: number];
}>();

const { t } = useI18n();

function extensionOf(name: string): string {
    const dot = name.lastIndexOf(".");
    return dot >= 0 && dot < name.length - 1 ? name.slice(dot + 1) : "";
}

/** 可读类型：扩展名优先，其次 MIME 子类型；两者都缺时回落到本地化的「文件」。 */
function typeLabel(file: File): string {
    const extension = extensionOf(file.name);
    if (extension) return extension.toUpperCase();
    const subtype = file.type.split("/")[1];
    return subtype ? subtype.toUpperCase() : t("common.files");
}
</script>

<template>
    <div v-if="attachments.length" class="flex flex-wrap gap-2">
        <div
            v-for="(file, i) in attachments"
            :key="file.name + i"
            class="relative min-w-0 max-w-full"
            data-testid="selected-attachment"
        >
            <div
                class="flex w-64 max-w-full min-w-0 items-center gap-2 rounded-lg border bg-muted/20 p-1.5"
                :class="attachmentErrors[file.name] ? 'border-destructive' : 'border-border'"
            >
                <div
                    class="flex size-10 shrink-0 items-center justify-center overflow-hidden rounded-md bg-muted text-muted-foreground"
                >
                    <img
                        v-if="file.type.startsWith('image/')"
                        :src="objectUrl(file)"
                        alt=""
                        class="size-full object-cover"
                    />
                    <FileText v-else class="size-4" aria-hidden="true" />
                </div>
                <div class="min-w-0 flex-1">
                    <p
                        class="whitespace-normal break-words text-xs font-medium text-foreground"
                        :title="file.name"
                        data-testid="attachment-name"
                    >
                        {{ file.name }}
                    </p>
                    <p
                        class="flex min-w-0 items-center gap-1 text-[11px] text-muted-foreground"
                        data-testid="attachment-meta"
                    >
                        <span class="shrink-0 font-mono">{{ typeLabel(file) }}</span>
                        <span aria-hidden="true">·</span>
                        <span class="truncate">{{ formatFileSize(file.size) }}</span>
                    </p>
                </div>
                <button
                    type="button"
                    class="inline-flex size-6 shrink-0 items-center justify-center rounded-sm text-sm text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring/50 focus-visible:outline-none"
                    data-testid="remove-attachment-button"
                    :aria-label="`${t('common.removeFile')}: ${file.name}`"
                    :title="`${t('common.removeFile')}: ${file.name}`"
                    @click="emit('remove', i)"
                >
                    ×
                </button>
            </div>
            <div
                v-if="attachmentErrors[file.name]"
                data-testid="attachment-upload-error"
                class="mt-1 w-64 max-w-full space-y-1 px-1 text-xs text-destructive"
            >
                <span class="block" :title="attachmentErrors[file.name]">
                    {{ t("multimodal.uploadFailed") }}:
                    <span class="break-words">{{ attachmentErrors[file.name] }}</span>
                </span>
                <div class="flex gap-1">
                    <button
                        type="button"
                        data-testid="attachment-retry-button"
                        class="font-medium underline underline-offset-2 hover:no-underline"
                        @click="emit('retry')"
                    >
                        {{ t("common.retry") }}
                    </button>
                    <button
                        type="button"
                        data-testid="attachment-error-remove-button"
                        class="font-medium underline underline-offset-2 hover:no-underline"
                        @click="emit('remove', i)"
                    >
                        {{ t("settings.removeServer") }}
                    </button>
                </div>
            </div>
        </div>
    </div>
</template>
