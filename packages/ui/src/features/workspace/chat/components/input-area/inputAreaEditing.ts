import type { AttachmentFile } from "../../../../../types";

/** 发送键禁用判据（无收件人 / 队列态 / 空草稿且无附件）。 */
export function sendDisabledFor(input: {
    noAgentRecipient: boolean;
    queueMode: boolean;
    text: string;
    attachmentCount: number;
    queueFull: boolean;
    queueSubmitting: boolean;
    queueActionBusy: boolean;
}): boolean {
    // 没有参与者 = 没有收件人。发送键保持禁用，草稿留在输入框；不向 CP 发请求。
    if (input.noAgentRecipient) return true;
    if (input.queueMode) {
        return (
            !input.text.trim() || input.queueFull || input.queueSubmitting || input.queueActionBusy
        );
    }
    return !input.text.trim() && input.attachmentCount === 0;
}

export type ComposerTrigger =
    | { kind: "none" }
    | { kind: "mention"; anchor: number; filter: string }
    | { kind: "slash"; filter: string };

/**
 * 由草稿与光标推导触发菜单状态：`@` 提及优先，其次整串 `/` 命令，否则关闭菜单。
 *
 * <p>`findAnchor` 来自 `useTriggerMenu`（同一套词边界判据），显式传入以免这里复制一份。</p>
 */
export function composerTriggerFor(input: {
    value: string;
    caret: number;
    findAnchor: (value: string, caret: number) => number;
}): ComposerTrigger {
    const at = input.findAnchor(input.value, input.caret);
    if (at >= 0) {
        return {
            kind: "mention",
            anchor: at,
            filter: input.value.slice(at + 1, input.caret),
        };
    }
    if (input.value === "/" || (input.value.startsWith("/") && !input.value.includes(" "))) {
        return { kind: "slash", filter: input.value.slice(1) };
    }
    return { kind: "none" };
}

/** 提及 token 插入：返回新草稿与插入后的光标位置。 */
export function mentionTokenInsertion(input: {
    value: string;
    caret: number;
    anchor: number;
    name: string;
}): { value: string; position: number } {
    const anchor = input.anchor >= 0 ? input.anchor : input.caret;
    const before = input.value.slice(0, anchor);
    const after = input.value.slice(input.caret);
    const inserted = `@${input.name} `;
    return {
        value: `${before}${inserted}${after}`,
        position: before.length + inserted.length,
    };
}

/**
 * 把 `@displayName` 追加进草稿（参与者面板的「提及」）：只改本地草稿，不发消息。
 */
export function mentionDraftFor(current: string, name: string): string {
    const mention = `@${name}`;
    if (!current.trim()) return `${mention} `;
    if (current.endsWith(" ") || current.endsWith("\n")) return `${current}${mention} `;
    return `${current} ${mention} `;
}

/** 队列模式下按「同 name + size + type」优先、退化为同 name 配对已上传文件。 */
export function pairUploadedFiles(
    filesToUpload: readonly File[],
    uploaded: readonly AttachmentFile[],
): Map<File, AttachmentFile> {
    const matchedFiles = new Set<File>();
    const pairs = new Map<File, AttachmentFile>();
    for (const item of uploaded) {
        const file =
            filesToUpload.find(
                (candidate) =>
                    !matchedFiles.has(candidate) &&
                    candidate.name === item.name &&
                    candidate.size === item.size &&
                    candidate.type === item.type,
            ) ??
            filesToUpload.find(
                (candidate) => !matchedFiles.has(candidate) && candidate.name === item.name,
            );
        if (file) {
            pairs.set(file, item);
            matchedFiles.add(file);
        }
    }
    return pairs;
}

/** 键盘落在触发菜单内时的动作（不做 DOM 操作，只算下一个索引或语义动作）。 */
export type TriggerKeyAction =
    | { type: "none" }
    | { type: "index"; index: number }
    | { type: "select" }
    | { type: "close" };

export function triggerKeyActionFor(input: {
    key: string;
    count: number;
    index: number;
}): TriggerKeyAction {
    if (input.count === 0) return { type: "none" };
    if (input.key === "ArrowDown") {
        return { type: "index", index: (input.index + 1) % input.count };
    }
    if (input.key === "ArrowUp") {
        return { type: "index", index: input.index > 0 ? input.index - 1 : input.count - 1 };
    }
    if (input.key === "Enter" || input.key === "Tab") return { type: "select" };
    if (input.key === "Escape") return { type: "close" };
    return { type: "none" };
}
