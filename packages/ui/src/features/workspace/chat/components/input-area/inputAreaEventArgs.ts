import type { AttachmentFile } from "../../../../../types";
import type { ComposerSendPayload } from "./inputAreaSubmit";

/** `InputAreaEmits` 的位置参数元组：模板与既有 spec 都按位置发，形状不能变。 */
export type ComposerEventArgs = [
    content: string,
    attachments: AttachmentFile[] | undefined,
    asParticipantId: undefined,
    cc: string[] | undefined,
    toParticipantIds: string[] | undefined,
    draftRevision: number,
];

/** 对象载荷 → 位置参数：composer 内部收对象，跨组件 emit 仍是位置契约。 */
export function composerEventArgs(payload: ComposerSendPayload): ComposerEventArgs {
    return [
        payload.text,
        payload.attachments,
        undefined,
        payload.cc,
        payload.to,
        payload.draftRevision,
    ];
}
