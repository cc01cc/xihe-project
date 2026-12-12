/**
 * composer 的待发附件草稿：校验、object URL 生命周期与移除。
 * 附件草稿状态（从 InputArea 拆出，object URL 的创建必配对释放语义不变）。
 */
import { onBeforeUnmount, ref, type Ref } from "vue";
import { toast } from "vue-sonner";
import { validateAttachment } from "../../../../../services/attachmentService";

export function useComposerAttachments(deps: { input: Ref<string> }) {
    const attachments = ref<File[]>([]);
    const attachmentErrors = ref<Record<string, string>>({});

    /**
     * 本地图片预览的 object URL 必须创建必配对释放。
     * 按 File 缓存（同一文件只建一次），移除/清空/卸载时 revoke。
     */
    const attachmentObjectUrls = new Map<File, string>();

    function revokeAttachmentUrl(file: File): void {
        const url = attachmentObjectUrls.get(file);
        if (!url) return;
        URL.revokeObjectURL(url);
        attachmentObjectUrls.delete(file);
    }

    function revokeAllAttachmentUrls(): void {
        for (const url of attachmentObjectUrls.values()) URL.revokeObjectURL(url);
        attachmentObjectUrls.clear();
    }

    onBeforeUnmount(revokeAllAttachmentUrls);

    function addAttachment(files: File[]) {
        const validFiles: File[] = [];
        for (const file of files) {
            const validation = validateAttachment(file);
            if (!validation.valid) {
                toast.error(`${file.name}: ${validation.reason}`);
                continue;
            }
            validFiles.push(file);
        }
        attachments.value.push(...validFiles);
    }

    function addAttachmentBlob(blob: Blob) {
        const file = new File([blob], "capture.png", { type: "image/png" });
        addAttachment([file]);
    }

    function removeAttachment(index: number) {
        const file = attachments.value[index];
        if (file) {
            const nextErrors = { ...attachmentErrors.value };
            delete nextErrors[file.name];
            attachmentErrors.value = nextErrors;
            revokeAttachmentUrl(file);
        }
        attachments.value.splice(index, 1);
    }

    function handleTranscript(text: string) {
        deps.input.value += text;
    }

    function attachmentObjectUrl(file: File): string {
        const existing = attachmentObjectUrls.get(file);
        if (existing) return existing;
        const url = URL.createObjectURL(file);
        attachmentObjectUrls.set(file, url);
        return url;
    }

    return {
        attachments,
        attachmentErrors,
        addAttachment,
        addAttachmentBlob,
        removeAttachment,
        handleTranscript,
        attachmentObjectUrl,
        revokeAllAttachmentUrls,
    };
}
