import type { AttachmentFile } from "../../../../../types";
import { pairUploadedFiles } from "./inputAreaEditing";

interface UploadResult {
    success: AttachmentFile[];
    failed: { name: string; reason: string }[];
}

/** composer 交出去的提交载荷：位置参数会一路长到 5 个，收成一个对象再跨组件传。 */
export interface ComposerSendPayload {
    text: string;
    attachments: AttachmentFile[] | undefined;
    cc: string[] | undefined;
    to: string[] | undefined;
    draftRevision: number;
}

interface ComposerSubmitDeps {
    text: string;
    sessionId: string;
    queueMode: boolean;
    queueSubmitting: boolean;
    queueActionBusy: boolean;
    slashCommands: readonly { key: string }[];
    executeSlash: (command: never) => Promise<void>;
    sendDisabled: boolean;
    isUploading: boolean;
    setUploading: (value: boolean) => void;
    attachments: File[];
    uploadedByFile: WeakMap<File, Map<string, AttachmentFile>>;
    resetAttachmentErrors: () => Record<string, string>;
    uploadAttachments: (sessionId: string, files: File[]) => Promise<UploadResult>;
    notifyError: (message: string) => void;
    ccIds: readonly string[];
    toTargets: string[] | undefined;
    draftRevision: number;
    emitSend: (payload: ComposerSendPayload) => void;
    emitQueue: (payload: ComposerSendPayload) => void;
}

/**
 * 一次 composer 提交：命令优先、上传配对、再按 queue/send 分发。
 *
 * <p>纯编排 —— 所有状态由调用方以引用/取值函数传入（附件数组、上传登记表、错误表原地变更，
 * 不在这里另存一份），所以多次调用不会互相串状态。</p>
 */
export async function submitComposer(deps: ComposerSubmitDeps): Promise<void> {
    const text = deps.text.trim();
    // A registered command submitted as text (menu already closed, e.g. a trailing space) must
    // still run through the command path — otherwise the literal "/help" would be emitted as the
    // user's message.
    const command = deps.slashCommands.find((cmd) => cmd.key === text);
    if (command) {
        await deps.executeSlash(command as never);
        return;
    }
    if (deps.sendDisabled || deps.isUploading || deps.queueSubmitting || deps.queueActionBusy)
        return;
    const uploadSessionId = deps.sessionId;
    let uploadedForSubmit: AttachmentFile[] = [];
    let uploadFailed = false;

    if (deps.attachments.length > 0) {
        const filesToUpload = deps.queueMode
            ? deps.attachments.filter(
                  (file) => !deps.uploadedByFile.get(file)?.has(uploadSessionId),
              )
            : deps.attachments;
        if (filesToUpload.length > 0) {
            deps.setUploading(true);
            const errors = deps.resetAttachmentErrors();
            try {
                const { success, failed } = await deps.uploadAttachments(
                    uploadSessionId,
                    filesToUpload,
                );
                if (deps.sessionId !== uploadSessionId) return;
                uploadedForSubmit = success;
                uploadFailed = failed.length > 0;
                for (const item of failed) {
                    errors[item.name] = item.reason;
                    deps.notifyError(`${item.name}: ${item.reason}`);
                }
                if (deps.queueMode) {
                    for (const [file, uploaded] of pairUploadedFiles(filesToUpload, success)) {
                        const bySession =
                            deps.uploadedByFile.get(file) ?? new Map<string, AttachmentFile>();
                        bySession.set(uploadSessionId, uploaded);
                        deps.uploadedByFile.set(file, bySession);
                    }
                }
            } finally {
                deps.setUploading(false);
            }
        }
        if (deps.queueMode) {
            uploadedForSubmit = deps.attachments
                .map((file) => deps.uploadedByFile.get(file)?.get(uploadSessionId))
                .filter((attachment): attachment is AttachmentFile => attachment !== undefined);
        }
    }

    if (deps.queueMode && uploadFailed) return;
    if (deps.attachments.length > 0 && uploadedForSubmit.length === 0) return;
    const attachmentsPayload = uploadedForSubmit.length > 0 ? uploadedForSubmit : undefined;
    const ccPayload = deps.ccIds.length > 0 ? [...deps.ccIds] : undefined;
    if (deps.queueMode) {
        deps.emitQueue({
            text,
            attachments: attachmentsPayload,
            cc: ccPayload,
            to: deps.toTargets,
            draftRevision: deps.draftRevision,
        });
    } else {
        deps.emitSend({
            text,
            attachments: attachmentsPayload,
            cc: ccPayload,
            to: deps.toTargets,
            draftRevision: deps.draftRevision,
        });
    }
}
