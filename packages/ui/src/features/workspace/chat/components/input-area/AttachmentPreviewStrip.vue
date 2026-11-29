<script setup lang="ts">
import { useI18n } from "vue-i18n";

/**
 * composer 已选附件预览条（含上传失败的重试 / 移除）。
 * 来源：InputArea.vue（task-1584 结构拆分，模板与 testid 原样搬迁，无行为变更）。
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
</script>

<template>
    <div v-if="attachments.length" class="flex flex-wrap gap-2">
        <div
            v-for="(file, i) in attachments"
            :key="file.name + i"
            class="relative group"
            data-testid="selected-attachment"
        >
            <div
                class="relative flex h-16 w-16 items-center justify-center overflow-hidden rounded border bg-muted/30 text-xs text-muted-foreground"
                :class="attachmentErrors[file.name] ? 'border-destructive' : ''"
            >
                <img
                    v-if="file.type.startsWith('image/')"
                    :src="objectUrl(file)"
                    class="w-full h-full object-cover"
                />
                <span v-else class="p-1">{{ file.name }}</span>
                <span
                    v-if="attachmentErrors[file.name]"
                    class="absolute inset-x-0 bottom-0 bg-destructive px-1 py-0.5 text-center text-xs font-medium text-destructive-foreground"
                >
                    {{ t("multimodal.uploadFailed") }}
                </span>
            </div>
            <button
                class="absolute -top-1.5 -right-1.5 w-5 h-5 rounded-full bg-muted text-muted-foreground text-xs flex items-center justify-center opacity-0 transition-opacity group-hover:opacity-100 hover:text-foreground"
                data-testid="remove-attachment-button"
                @click="emit('remove', i)"
            >
                ×
            </button>
            <div
                v-if="attachmentErrors[file.name]"
                data-testid="attachment-upload-error"
                class="mt-1 w-16 space-y-1 text-xs text-destructive"
            >
                <span class="block truncate" :title="attachmentErrors[file.name]">{{
                    t("multimodal.uploadFailed")
                }}</span>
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
