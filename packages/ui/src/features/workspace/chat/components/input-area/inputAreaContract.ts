import type { AttachmentFile } from "../../../../../types";

/** composer 的对外契约：props / emits 与组件同批维护，避免组件文件被类型块撑大。 */
export interface InputAreaProps {
    sessionId: string;
    isStreaming?: boolean;
    queueMode?: boolean;
    /** B1-04: why queue mode is on — a live turn, a paused queue, or only queued items. */
    queueNotice?: "running" | "paused" | "queued" | "full" | null;
    queueFull?: boolean;
    queuePaused?: boolean;
    queueSubmitting?: boolean;
    queueActionBusy?: boolean;
}

export type InputAreaEmits = {
    send: [
        content: string,
        attachments?: AttachmentFile[],
        asParticipantId?: string,
        cc?: string[],
        toParticipantIds?: string[],
        /** 草稿代次（内容一变就 +1，含清空）—— 幂等键槽据此判断「这是不是同一份稿」。 */
        draftRevision?: number,
    ];
    queue: [
        content: string,
        attachments?: AttachmentFile[],
        asParticipantId?: string,
        cc?: string[],
        toParticipantIds?: string[],
        /** 草稿代次，见 send 的同名字段。 */
        draftRevision?: number,
    ];
    stop: [];
    /**
     * 模型 chip 是可点入口：未绑定去绑定连接，已绑定去核对当前路由。
     * 落点不由本组件拼路由：`settingsIa.settingsDomainPath("user", "model-config")` 是唯一稳妥的
     * 构造方式，宿主页（ChatPanel 的 openProviderSettings）已经用过它一次。
     */
    settings: [];
};
